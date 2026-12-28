package com.dongpiandi.voicehelper.assistant

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class McpStreamableHttpClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun initializeThenToolCallUsesJsonSessionAndBearerHeaders() = runBlocking {
        server.enqueue(initializeResponse(sessionId = "session-1"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            jsonResponse(
                toolResultBody(
                    id = 2,
                    structuredContent =
                        JSONObject()
                            .put("taskId", "task-1")
                            .put("status", "queued"),
                    text = "{\"taskId\":\"task-1\"}",
                ),
            ),
        )

        val result =
            newClient().callTool(
                name = "magpie-voice-helper_voice_codex_start",
                arguments =
                    JSONObject()
                        .put("prompt", "打开哔哩哔哩")
                        .put("requestId", "request-1"),
            )

        assertFalse(result.isError)
        assertEquals("task-1", result.structuredContent?.getString("taskId"))
        assertEquals("queued", result.structuredContent?.getString("status"))
        assertEquals("{\"taskId\":\"task-1\"}", result.text)
        assertEquals(1, result.content.size)
        assertEquals("text", result.content.single().type)
        assertEquals(3, server.requestCount)

        val initialize = requireRequest()
        assertPostHeaders(initialize, hasSession = false)
        assertNull(initialize.getHeader("Mcp-Session-Id"))
        assertNull(initialize.getHeader("MCP-Protocol-Version"))
        val initializeBody = JSONObject(initialize.body.readUtf8())
        assertEquals("2.0", initializeBody.getString("jsonrpc"))
        assertEquals(1L, initializeBody.getLong("id"))
        assertEquals("initialize", initializeBody.getString("method"))
        val initializeParams = initializeBody.getJSONObject("params")
        assertEquals("2025-06-18", initializeParams.getString("protocolVersion"))
        assertEquals(0, initializeParams.getJSONObject("capabilities").length())
        val clientInfo = initializeParams.getJSONObject("clientInfo")
        assertEquals(McpStreamableHttpClient.CLIENT_NAME, clientInfo.getString("name"))
        assertEquals(McpStreamableHttpClient.CLIENT_VERSION, clientInfo.getString("version"))

        val initialized = requireRequest()
        assertPostHeaders(initialized, hasSession = true)
        assertEquals("session-1", initialized.getHeader("Mcp-Session-Id"))
        val initializedBody = JSONObject(initialized.body.readUtf8())
        assertEquals("2.0", initializedBody.getString("jsonrpc"))
        assertEquals("notifications/initialized", initializedBody.getString("method"))
        assertFalse(initializedBody.has("id"))

        val toolCall = requireRequest()
        assertPostHeaders(toolCall, hasSession = true)
        assertEquals("session-1", toolCall.getHeader("Mcp-Session-Id"))
        val toolBody = JSONObject(toolCall.body.readUtf8())
        assertEquals("2.0", toolBody.getString("jsonrpc"))
        assertEquals(2L, toolBody.getLong("id"))
        assertEquals("tools/call", toolBody.getString("method"))
        val toolParams = toolBody.getJSONObject("params")
        assertEquals("magpie-voice-helper_voice_codex_start", toolParams.getString("name"))
        assertEquals("打开哔哩哔哩", toolParams.getJSONObject("arguments").getString("prompt"))
        assertEquals("request-1", toolParams.getJSONObject("arguments").getString("requestId"))
    }

    @Test
    fun initializeAndToolResponsesSupportSseWithProgressAndMultilineData() = runBlocking {
        val initializeSse =
            "event: message\n" +
                "data: ${jsonRpcResult(1, initializeResult())}\n\n"
        server.enqueue(sseResponse(initializeSse, sessionId = "session-sse"))
        server.enqueue(MockResponse().setResponseCode(202))
        val toolSse =
            ": keepalive\n\n" +
                "event: progress\n" +
                "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"," +
                "\"params\":{\"progress\":1}}\n\n" +
                "event: message\n" +
                "data: {\"jsonrpc\":\"2.0\",\n" +
                "data: \"id\":2,\n" +
                "data: \"result\":{\"content\":[{\"type\":\"text\",\"text\":\"started\"}]," +
                "\"structuredContent\":{\"taskId\":\"t1\",\"status\":\"running\"}," +
                "\"isError\":false}}\n\n"
        server.enqueue(sseResponse(toolSse))

        val result = newClient().callTool("magpie-voice-helper_voice_codex_start", JSONObject())

        assertEquals("t1", result.structuredContent?.getString("taskId"))
        assertEquals("running", result.structuredContent?.getString("status"))
        assertEquals("started", result.text)
        assertFalse(result.isError)
        assertEquals(3, server.requestCount)
        assertNull(requireRequest().getHeader("Mcp-Session-Id"))
        assertEquals("session-sse", requireRequest().getHeader("Mcp-Session-Id"))
        assertEquals("session-sse", requireRequest().getHeader("Mcp-Session-Id"))
    }

    @Test
    fun sessionIsReusedAcrossCalls() = runBlocking {
        server.enqueue(initializeResponse(sessionId = "session-reuse"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(jsonResponse(toolResultBody(id = 2, structuredContent = JSONObject())))
        server.enqueue(jsonResponse(toolResultBody(id = 3, structuredContent = JSONObject())))

        val client = newClient()
        client.callTool("tool", JSONObject())
        client.callTool("tool", JSONObject())

        assertEquals(4, server.requestCount)
        drainRequests(3)
        val secondToolCall = requireRequest()
        assertEquals("session-reuse", secondToolCall.getHeader("Mcp-Session-Id"))
        assertEquals(3L, JSONObject(secondToolCall.body.readUtf8()).getLong("id"))
    }

    @Test
    fun sessionResetsWhenEndpointOrKeyChanges() = runBlocking {
        var endpoint = server.url("/mcp/magpie/tools").toString()
        var apiKey = "key-one"
        val client =
            McpStreamableHttpClient(
                endpointProvider = { endpoint },
                apiKeyProvider = { apiKey },
                httpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
                requestTimeoutMs = 2_000L,
                maxResponseBytes = 64 * 1024L,
            )

        server.enqueue(initializeResponse(sessionId = "session-one"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(jsonResponse(toolResultBody(id = 2, structuredContent = JSONObject())))
        client.callTool("tool", JSONObject())
        drainRequests(3)

        endpoint = server.url("/mcp/magpie/tools/voice-helper").toString()
        apiKey = "key-two"
        server.enqueue(initializeResponse(id = 3, sessionId = "session-two"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(jsonResponse(toolResultBody(id = 4, structuredContent = JSONObject())))

        client.callTool("tool", JSONObject())

        val secondInitialize = requireRequest()
        assertEquals("/mcp/magpie/tools/voice-helper", secondInitialize.path)
        assertEquals("Bearer key-two", secondInitialize.getHeader("Authorization"))
        assertNull(secondInitialize.getHeader("Mcp-Session-Id"))
        assertEquals(
            "session-two",
            requireRequest().getHeader("Mcp-Session-Id"),
        )
        assertEquals(
            "session-two",
            requireRequest().getHeader("Mcp-Session-Id"),
        )
    }

    @Test
    fun sessionExpiryClearsSessionWithoutReplayingRequest() = runBlocking {
        val client = newClient()
        server.enqueue(initializeResponse(sessionId = "expired-session"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(MockResponse().setResponseCode(404))

        val expired =
            expectMcpFailure {
                client.callTool("magpie-voice-helper_voice_codex_start", JSONObject())
            }
        assertTrue(expired is McpClientException.SessionExpired)
        assertEquals(3, server.requestCount)
        drainRequests(3)

        server.enqueue(initializeResponse(id = 3, sessionId = "fresh-session"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(jsonResponse(toolResultBody(id = 4, structuredContent = JSONObject())))

        client.callTool("magpie-voice-helper_voice_codex_start", JSONObject())

        val freshInitialize = requireRequest()
        assertNull(freshInitialize.getHeader("Mcp-Session-Id"))
        assertEquals(
            "fresh-session",
            requireRequest().getHeader("Mcp-Session-Id"),
        )
        assertEquals(
            "fresh-session",
            requireRequest().getHeader("Mcp-Session-Id"),
        )
    }

    @Test
    fun listToolsReturnsAllToolNamesAcrossPages() = runBlocking {
        server.enqueue(initializeResponse(sessionId = "session-list"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            jsonResponse(
                jsonRpcResult(
                    2,
                    JSONObject()
                        .put(
                            "tools",
                            JSONArray().put(
                                JSONObject().put(
                                    "name",
                                    "magpie-voice-helper_voice_codex_start",
                                ),
                            ),
                        )
                        .put("nextCursor", "page-2"),
                ),
            ),
        )
        server.enqueue(
            jsonResponse(
                jsonRpcResult(
                    3,
                    JSONObject().put(
                        "tools",
                        JSONArray()
                            .put(
                                JSONObject().put(
                                    "name",
                                    "magpie-voice-helper_voice_codex_get",
                                ),
                            )
                            .put(
                                JSONObject().put(
                                    "name",
                                    "magpie-voice-helper_voice_codex_cancel",
                                ),
                            ),
                    ),
                ),
            ),
        )

        val names = newClient().listTools()

        assertEquals(
            listOf(
                "magpie-voice-helper_voice_codex_start",
                "magpie-voice-helper_voice_codex_get",
                "magpie-voice-helper_voice_codex_cancel",
            ),
            names,
        )
        assertEquals(4, server.requestCount)
        val initialize = requireRequest()
        assertEquals("initialize", JSONObject(initialize.body.readUtf8()).getString("method"))
        val initialized = requireRequest()
        assertEquals(
            "notifications/initialized",
            JSONObject(initialized.body.readUtf8()).getString("method"),
        )
        val firstPage = requireRequest()
        assertEquals("session-list", firstPage.getHeader("Mcp-Session-Id"))
        val firstPageBody = JSONObject(firstPage.body.readUtf8())
        assertEquals("tools/list", firstPageBody.getString("method"))
        assertEquals(0, firstPageBody.getJSONObject("params").length())
        val secondPage = requireRequest()
        val secondPageBody = JSONObject(secondPage.body.readUtf8())
        assertEquals("tools/list", secondPageBody.getString("method"))
        assertEquals("page-2", secondPageBody.getJSONObject("params").getString("cursor"))
    }

    @Test
    fun toolIsErrorIsReturnedWithStructuredContent() = runBlocking {
        server.enqueue(initializeResponse(sessionId = "session-error"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            jsonResponse(
                toolResultBody(
                    id = 2,
                    structuredContent = JSONObject().put("errorCode", "CODEX_FAILED"),
                    text = "private failure detail",
                    isError = true,
                ),
            ),
        )

        val result = newClient().callTool("tool", JSONObject())

        assertTrue(result.isError)
        assertEquals("CODEX_FAILED", result.structuredContent?.getString("errorCode"))
        assertEquals("private failure detail", result.text)
    }

    @Test
    fun authenticationFailureIsClassifiedWithoutRetryOrLeak() = runBlocking {
        listOf(401, 403).forEach { status ->
            val isolated = MockWebServer()
            isolated.start()
            try {
                isolated.enqueue(
                    MockResponse()
                        .setResponseCode(status)
                        .setBody("private authentication detail"),
                )

                val error =
                    expectMcpFailure {
                        newClient(
                            endpoint = isolated.url("/mcp/magpie/tools").toString(),
                        ).callTool("tool", JSONObject())
                    }

                assertTrue(error is McpClientException.Authentication)
                assertEquals(status, (error as McpClientException.Authentication).statusCode)
                assertFalse(error.message.orEmpty().contains("private"))
                assertEquals(1, isolated.requestCount)
            } finally {
                isolated.shutdown()
            }
        }
    }

    @Test
    fun serverFailureDoesNotRetryOrLeakBody() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("private server detail"),
        )

        val error =
            expectMcpFailure {
                newClient().callTool("tool", JSONObject())
            }

        assertTrue(error is McpClientException.Http)
        assertEquals(500, (error as McpClientException.Http).statusCode)
        assertFalse(error.message.orEmpty().contains("private"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun redirectsAreNotFollowed() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", server.url("/redirected").toString()),
        )

        val error =
            expectMcpFailure {
                newClient().callTool("tool", JSONObject())
            }

        assertTrue(error is McpClientException.Http)
        assertEquals(302, (error as McpClientException.Http).statusCode)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun jsonRpcErrorIsClassifiedWithoutServerMessage() = runBlocking {
        server.enqueue(initializeResponse(sessionId = "session-rpc"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", 2)
                    .put(
                        "error",
                        JSONObject()
                            .put("code", -32602)
                            .put("message", "private rpc detail"),
                    )
                    .toString(),
            ),
        )

        val error =
            expectMcpFailure {
                newClient().callTool("tool", JSONObject())
            }

        assertTrue(error is McpClientException.Rpc)
        assertEquals(-32602, (error as McpClientException.Rpc).code)
        assertFalse(error.message.orEmpty().contains("private"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun malformedOrMismatchedJsonIsAProtocolError() = runBlocking {
        val client = newClient()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{not-json"),
        )

        val malformed =
            expectMcpFailure {
                client.callTool("tool", JSONObject())
            }
        assertTrue(malformed is McpClientException.Protocol)
        assertEquals(1, server.requestCount)

        server.enqueue(initializeResponse(id = 2, sessionId = "session-2"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(jsonResponse(toolResultBody(id = 999, structuredContent = JSONObject())))

        val mismatched =
            expectMcpFailure {
                client.callTool("tool", JSONObject())
            }
        assertTrue(mismatched is McpClientException.Protocol)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun oversizedJsonResponseIsRejected() = runBlocking {
        server.enqueue(initializeResponse(sessionId = "session-large"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            jsonResponse(
                toolResultBody(
                    id = 2,
                    structuredContent = JSONObject(),
                    text = "x".repeat(600),
                ),
            ),
        )

        val error =
            expectMcpFailure {
                newClient(maxResponseBytes = 300L).callTool("tool", JSONObject())
            }

        assertTrue(error is McpClientException.ResponseTooLarge)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun oversizedSseResponseIsRejected() = runBlocking {
        server.enqueue(initializeResponse(sessionId = "session-large-sse"))
        server.enqueue(MockResponse().setResponseCode(202))
        val oversizedSse =
            "data: ${toolResultBody(id = 2, structuredContent = JSONObject(), text = "x".repeat(600))}\n\n"
        server.enqueue(sseResponse(oversizedSse))

        val error =
            expectMcpFailure {
                newClient(maxResponseBytes = 300L).callTool("tool", JSONObject())
            }

        assertTrue(error is McpClientException.ResponseTooLarge)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun invalidConfigurationFailsWithoutNetwork() = runBlocking {
        val invalidEndpoint =
            expectMcpFailure {
                newClient(
                    endpoint = server.url("/v1/responses").toString(),
                ).callTool("tool", JSONObject())
            }
        assertTrue(invalidEndpoint is McpClientException.Configuration)

        val invalidKey =
            expectMcpFailure {
                newClient(apiKey = "").callTool("tool", JSONObject())
            }
        assertTrue(invalidKey is McpClientException.Configuration)

        val invalidToolName =
            expectMcpFailure {
                newClient().callTool("", JSONObject())
            }
        assertTrue(invalidToolName is McpClientException.Configuration)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun coroutineCancellationCancelsCallAndSendsCancelledNotification() = runBlocking {
        val activeCall = AtomicReference<Call>()
        val listener =
            object : EventListener() {
                override fun callStart(call: Call) {
                    activeCall.set(call)
                }
            }
        val client =
            newClient(
                httpClient =
                    OkHttpClient.Builder()
                        .eventListener(listener)
                        .build(),
                requestTimeoutMs = 5_000L,
            )

        server.enqueue(initializeResponse(sessionId = "session-cancel"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            jsonResponse(
                toolResultBody(
                    id = 2,
                    structuredContent = JSONObject().put("taskId", "warm"),
                ),
            ),
        )
        client.callTool("warmup", JSONObject())
        drainRequests(3)
        activeCall.set(null)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setResponseCode(202))
        val job =
            async(start = CoroutineStart.UNDISPATCHED) {
                client.callTool("magpie-voice-helper_voice_codex_get", JSONObject())
            }

        val hangingRequest = requireRequest()
        val hangingId = JSONObject(hangingRequest.body.readUtf8()).getLong("id")
        val hangingCall = awaitActiveCall(activeCall)
        job.cancel()
        try {
            job.await()
            fail("CancellationException was not propagated")
        } catch (_: CancellationException) {
        }

        val cancelRequest = requireRequest()
        assertTrue(awaitCanceled(hangingCall))
        assertEquals("POST", cancelRequest.method)
        assertEquals("session-cancel", cancelRequest.getHeader("Mcp-Session-Id"))
        assertEquals("2025-06-18", cancelRequest.getHeader("MCP-Protocol-Version"))
        assertEquals("Bearer test-key", cancelRequest.getHeader("Authorization"))
        val cancelBody = JSONObject(cancelRequest.body.readUtf8())
        assertEquals("notifications/cancelled", cancelBody.getString("method"))
        assertFalse(cancelBody.has("id"))
        val cancelParams = cancelBody.getJSONObject("params")
        assertEquals(hangingId, cancelParams.getLong("requestId"))
        assertEquals("cancelled", cancelParams.getString("reason"))
        assertEquals(5, server.requestCount)
    }

    @Test
    fun requestTimeoutCancelsCallAndSendsCancelledNotification() = runBlocking {
        val client = newClient(requestTimeoutMs = 400L)
        server.enqueue(initializeResponse(sessionId = "session-timeout"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(
            jsonResponse(
                toolResultBody(
                    id = 2,
                    structuredContent = JSONObject().put("taskId", "warm"),
                ),
            ),
        )
        client.callTool("warmup", JSONObject())
        drainRequests(3)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setResponseCode(202))
        val error =
            expectMcpFailure {
                client.callTool("magpie-voice-helper_voice_codex_get", JSONObject())
            }
        assertTrue(error is McpClientException.Timeout)

        val hangingRequest = requireRequest()
        val hangingId = JSONObject(hangingRequest.body.readUtf8()).getLong("id")
        val cancelRequest = requireRequest()
        val cancelBody = JSONObject(cancelRequest.body.readUtf8())
        assertEquals("notifications/cancelled", cancelBody.getString("method"))
        assertEquals(hangingId, cancelBody.getJSONObject("params").getLong("requestId"))
        assertEquals(5, server.requestCount)
    }

    private fun newClient(
        endpoint: String = server.url("/mcp/magpie/tools").toString(),
        apiKey: String = "test-key",
        httpClient: OkHttpClient =
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .build(),
        requestTimeoutMs: Long = 2_000L,
        maxResponseBytes: Long = 64 * 1024L,
    ): McpStreamableHttpClient =
        McpStreamableHttpClient(
            endpointProvider = { endpoint },
            apiKeyProvider = { apiKey },
            httpClient = httpClient,
            requestTimeoutMs = requestTimeoutMs,
            maxResponseBytes = maxResponseBytes,
        )

    private fun initializeResponse(
        id: Long = 1L,
        sessionId: String? = "session-1",
        body: String = jsonRpcResult(id, initializeResult()),
    ): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json; charset=utf-8")
            .apply {
                if (sessionId != null) {
                    setHeader("Mcp-Session-Id", sessionId)
                }
            }
            .setBody(body)

    private fun initializeResult(): JSONObject =
        JSONObject()
            .put("protocolVersion", McpStreamableHttpClient.PROTOCOL_VERSION)
            .put("capabilities", JSONObject().put("tools", JSONObject()))
            .put(
                "serverInfo",
                JSONObject()
                    .put("name", "magpie-tools")
                    .put("version", "0.1.7867"),
            )

    private fun toolResultBody(
        id: Long,
        structuredContent: JSONObject?,
        text: String? = null,
        isError: Boolean = false,
    ): String {
        val result =
            JSONObject()
                .put("content", JSONArray())
                .put("isError", isError)
        if (structuredContent != null) {
            result.put("structuredContent", structuredContent)
        }
        if (text != null) {
            result.put(
                "content",
                JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", text),
                ),
            )
        }
        return jsonRpcResult(id, result)
    }

    private fun jsonRpcResult(
        id: Long,
        result: Any,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)
            .toString()

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)

    private fun sseResponse(
        body: String,
        sessionId: String? = null,
    ): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream; charset=utf-8")
            .apply {
                if (sessionId != null) {
                    setHeader("Mcp-Session-Id", sessionId)
                }
            }
            .setBody(body)

    private fun assertPostHeaders(
        request: RecordedRequest,
        hasSession: Boolean,
    ) {
        assertEquals("POST", request.method)
        assertEquals("/mcp/magpie/tools", request.path)
        assertEquals("application/json, text/event-stream", request.getHeader("Accept"))
        assertTrue(
            request
                .getHeader("Content-Type")
                .orEmpty()
                .startsWith("application/json"),
        )
        assertEquals("Bearer test-key", request.getHeader("Authorization"))
        if (hasSession) {
            assertEquals("2025-06-18", request.getHeader("MCP-Protocol-Version"))
        }
    }

    private fun requireRequest(): RecordedRequest =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)) {
            "No request reached MockWebServer"
        }

    private fun drainRequests(count: Int) {
        repeat(count) {
            requireRequest().body.readUtf8()
        }
    }

    private suspend fun expectMcpFailure(
        block: suspend () -> Unit,
    ): McpClientException =
        try {
            block()
            throw AssertionError("Expected McpClientException")
        } catch (error: McpClientException) {
            error
        }

    private fun awaitActiveCall(activeCall: AtomicReference<Call>): Call {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (activeCall.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        return checkNotNull(activeCall.get()) {
            "Active OkHttp Call was not observed"
        }
    }

    private fun awaitCanceled(call: Call): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!call.isCanceled() && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        return call.isCanceled()
    }
}
