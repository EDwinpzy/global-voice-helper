package com.dongpiandi.voicehelper.assistant

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CodexMcpClientTest {
    private lateinit var server: FakeMcpServer

    @Before
    fun setUp() {
        server = FakeMcpServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun combinedEndpointStartsPollsAndReturnsFixedModelAnswer() = runBlocking {
        val getCount = AtomicInteger()
        server.toolHandler = { name, _ ->
            when (name) {
                "voice-codex_voice_codex_start" -> status("queued")
                "voice-codex_voice_codex_get" ->
                    if (getCount.incrementAndGet() == 1) {
                        status("running")
                    } else {
                        status("succeeded").put("answer", "**结论**\n- 已打开哔哩哔哩。")
                    }
                else -> error("unexpected tool: $name")
            }
        }

        val result =
            newClient().complete(
                userPrompt = "打开哔哩哔哩",
                history = listOf(ConversationTurn("上一问", "上一答")),
            )

        assertEquals(
            ChatResult(
                answer = "结论\n已打开哔哩哔哩。",
                model = CodexMcpClient.MODEL,
                usedWebSearch = false,
                action = null,
            ),
            result,
        )
        assertEquals("group/global-voice-helper", CodexMcpClient.MODEL)
        assertEquals(OpenAiChatClient.MODEL, CodexMcpClient.MODEL)

        val start = server.calls.first { it.name == "voice-codex_voice_codex_start" }
        val requestId = start.arguments.getString("requestId")
        assertEquals("打开哔哩哔哩", start.arguments.getString("prompt"))
        val history = start.arguments.getJSONArray("history")
        assertEquals(1, history.length())
        assertEquals("上一问", history.getJSONObject(0).getString("user"))
        assertEquals("上一答", history.getJSONObject(0).getString("assistant"))
        val gets = server.calls.filter { it.name == "voice-codex_voice_codex_get" }
        assertTrue(gets.size >= 2)
        assertTrue(gets.all { it.arguments.getString("requestId") == requestId })
        assertTrue(server.authorizations.all { it == "Bearer mcp-secret" })
    }

    @Test
    fun pluginSpecificEndpointUsesUnprefixedToolNames() = runBlocking {
        server.toolHandler = { name, _ ->
            when (name) {
                "voice_codex_start" -> status("running")
                "voice_codex_get" -> status("succeeded").put("answer", "完成")
                else -> error("unexpected tool: $name")
            }
        }

        val result =
            newClient(endpoint = "${server.baseUrl()}/mcp/magpie/tools/voice-codex")
                .complete("打开设置")

        assertEquals("完成", result.answer)
        assertEquals(
            listOf("voice_codex_start", "voice_codex_get"),
            server.calls.map(ToolCall::name),
        )
    }

    @Test
    fun failedTaskReturnsSafeMessageWithoutLeakingRemoteDetails() = runBlocking {
        val secretDetail = "private stderr with secret-token"
        server.toolHandler = { name, _ ->
            if (name.endsWith("_start")) {
                status("queued")
            } else {
                status("failed")
                    .put("errorCode", "executor_failed")
                    .put("stderr", secretDetail)
            }
        }

        val result = newClient().complete("打开投影仪")

        assertEquals(CodexMcpClient.SAFE_UNAVAILABLE_MESSAGE, result.answer)
        assertEquals("", result.model)
        assertFalse(result.answer.contains("stderr"))
        assertFalse(result.answer.contains("secret-token"))
    }

    @Test
    fun interruptedAndCancelledTasksReturnDistinctSafeMessages() = runBlocking {
        server.toolHandler = { name, _ ->
            when (name) {
                "voice-codex_voice_codex_start" -> status("running")
                else -> status("interrupted").put("answer", "stale answer")
            }
        }
        val interrupted = newClient().complete("继续任务")
        assertEquals(CodexMcpClient.SAFE_UNAVAILABLE_MESSAGE, interrupted.answer)
        assertFalse(interrupted.answer.contains("stale"))

        server.toolHandler = { name, _ ->
            when (name) {
                "voice-codex_voice_codex_start" -> status("running")
                else -> status("cancelled")
            }
        }
        val cancelled = newClient().complete("取消任务")
        assertEquals(CodexMcpClient.SAFE_CANCELLED_MESSAGE, cancelled.answer)
    }

    @Test
    fun totalTimeoutCancelsSameRequestAndReturnsTimeout() = runBlocking {
        server.toolHandler = { name, _ ->
            when (name) {
                "voice-codex_voice_codex_start" -> status("queued")
                "voice-codex_voice_codex_get" -> status("running")
                "voice-codex_voice_codex_cancel" -> status("cancelled")
                else -> error("unexpected tool: $name")
            }
        }

        val result =
            newClient(
                pollIntervalMs = 5L,
                totalTimeoutMs = 80L,
            ).complete("执行慢任务")

        assertEquals(CodexMcpClient.SAFE_TIMEOUT_MESSAGE, result.answer)
        val startId =
            server.calls.first { it.name == "voice-codex_voice_codex_start" }
                .arguments.getString("requestId")
        val cancel = server.calls.single { it.name == "voice-codex_voice_codex_cancel" }
        assertEquals(startId, cancel.arguments.getString("requestId"))
    }

    @Test
    fun coroutineCancellationSendsRemoteCancelAndPropagates() = runBlocking {
        val getSeen = CountDownLatch(1)
        server.toolHandler = { name, arguments ->
            when (name) {
                "voice-codex_voice_codex_start" -> status("running")
                "voice-codex_voice_codex_get" -> {
                    getSeen.countDown()
                    status("running")
                }
                "voice-codex_voice_codex_cancel" ->
                    status("cancelled").put(
                        "requestId",
                        arguments.getString("requestId"),
                    )
                else -> error("unexpected tool: $name")
            }
        }
        val observed = arrayOfNulls<CancellationException>(1)
        val job =
            launch(Dispatchers.Default) {
                try {
                    newClient(pollIntervalMs = 50L).complete("长任务")
                } catch (cancelled: CancellationException) {
                    observed[0] = cancelled
                    throw cancelled
                }
            }

        assertTrue(getSeen.await(2, TimeUnit.SECONDS))
        job.cancelAndJoin()

        assertNotNull(observed[0])
        val startId =
            server.calls.first { it.name == "voice-codex_voice_codex_start" }
                .arguments.getString("requestId")
        val cancel = server.calls.single { it.name == "voice-codex_voice_codex_cancel" }
        assertEquals(startId, cancel.arguments.getString("requestId"))
    }

    @Test
    fun authenticationFailureReturnsSafeMessageAndDoesNotRetryAnotherRoute() = runBlocking {
        server.overrideResponse = { request ->
            if (request.body.clone().readUtf8().contains("\"method\":\"initialize\"")) {
                MockResponse()
                    .setResponseCode(401)
                    .setBody("private unauthorized body")
            } else {
                null
            }
        }

        val result = newClient().complete("你好")

        assertEquals(CodexMcpClient.SAFE_AUTH_MESSAGE, result.answer)
        assertEquals("", result.model)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun toolIsErrorAndMalformedJsonMapToUnavailable() = runBlocking {
        server.rawToolResult = {
            JSONObject()
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "bad")))
                .put("isError", true)
        }

        val errorResult = newClient().complete("错误")
        assertEquals(CodexMcpClient.SAFE_REJECTED_MESSAGE, errorResult.answer)
        assertEquals(listOf("voice-codex_voice_codex_start"), server.calls.map(ToolCall::name))

        server.rawToolResult = {
            JSONObject()
                .put(
                    "content",
                    JSONArray().put(JSONObject().put("type", "text").put("text", "not-json")),
                )
                .put("isError", false)
        }
        val malformed = newClient().complete("坏响应")
        assertEquals(CodexMcpClient.SAFE_UNAVAILABLE_MESSAGE, malformed.answer)
    }

    @Test
    fun connectionTesterChecksRequiredTools() = runBlocking {
        server.toolNames =
            listOf(
                "voice-codex_voice_codex_start",
                "voice-codex_voice_codex_get",
                "voice-codex_voice_codex_cancel",
            )
        val ok =
            CodexMcpConnectionTester(
                configProvider = {
                    CodexMcpConfig(
                        endpoint = "${server.baseUrl()}/mcp/magpie/tools",
                        accessToken = "mcp-secret",
                    )
                },
            ).test()
        assertTrue(ok.ok)
        assertEquals("电脑 Codex 插件连接成功。", ok.message)

        server.toolNames = listOf("voice-codex_voice_codex_start")
        val missing =
            CodexMcpConnectionTester(
                configProvider = {
                    CodexMcpConfig(
                        endpoint = "${server.baseUrl()}/mcp/magpie/tools",
                        accessToken = "mcp-secret",
                    )
                },
            ).test()
        assertFalse(missing.ok)
        assertEquals(CodexMcpConnectionTester.SAFE_MISSING_TOOLS_MESSAGE, missing.message)
    }

    private fun newClient(
        endpoint: String = "${server.baseUrl()}/mcp/magpie/tools",
        pollIntervalMs: Long = 1L,
        totalTimeoutMs: Long = 2_000L,
    ): CodexMcpClient =
        CodexMcpClient(
            configProvider = {
                CodexMcpConfig(
                    endpoint = endpoint,
                    accessToken = "mcp-secret",
                )
            },
            requestIdProvider = { "request-1" },
            pollIntervalMs = pollIntervalMs,
            totalTimeoutMs = totalTimeoutMs,
        )

    private fun status(value: String): JSONObject = JSONObject().put("status", value)
}

private data class ToolCall(
    val name: String,
    val arguments: JSONObject,
)

private class FakeMcpServer {
    private val server = MockWebServer()
    val calls = CopyOnWriteArrayList<ToolCall>()
    val authorizations = CopyOnWriteArrayList<String>()
    var toolHandler: (String, JSONObject) -> JSONObject = { _, _ -> JSONObject() }
    var rawToolResult: (() -> JSONObject)? = null
    var toolNames: List<String> = emptyList()
    var overrideResponse: (RecordedRequest) -> MockResponse? = { null }
    var requestCount = 0
        private set

    fun start() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestCount += 1
                    overrideResponse(request)?.let { return it }
                    request.getHeader("Authorization")?.let(authorizations::add)
                    val body = JSONObject(request.body.readUtf8())
                    val method = body.getString("method")
                    val id = body.opt("id")
                    return when (method) {
                        "initialize" -> rpcResult(id, initializeResult())
                        "notifications/initialized" -> MockResponse().setResponseCode(202)
                        "tools/list" ->
                            rpcResult(
                                id,
                                JSONObject().put(
                                    "tools",
                                    JSONArray().apply {
                                        toolNames.forEach { name ->
                                            put(JSONObject().put("name", name))
                                        }
                                    },
                                ),
                            )
                        "tools/call" -> toolsCall(id, body.getJSONObject("params"))
                        else -> rpcError(id, -32601)
                    }
                }
            }
        server.start()
    }

    fun shutdown() {
        server.shutdown()
    }

    fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun toolsCall(
        id: Any?,
        params: JSONObject,
    ): MockResponse {
        val name = params.getString("name")
        val arguments = params.getJSONObject("arguments")
        calls += ToolCall(name, arguments)
        val result =
            rawToolResult?.invoke()
                ?: run {
                    val payload = toolHandler(name, arguments)
                    JSONObject()
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "text")
                                    .put("text", payload.toString()),
                            ),
                        )
                        .put("structuredContent", payload)
                        .put("isError", false)
                }
        return rpcResult(id, result)
    }

    private fun initializeResult(): JSONObject =
        JSONObject()
            .put("protocolVersion", "2025-06-18")
            .put("capabilities", JSONObject().put("tools", JSONObject()))
            .put("serverInfo", JSONObject().put("name", "fake").put("version", "1"))

    private fun rpcResult(
        id: Any?,
        result: JSONObject,
    ): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setHeader("Mcp-Session-Id", "session-1")
            .setBody(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("result", result)
                    .toString(),
            )

    private fun rpcError(
        id: Any?,
        code: Int,
    ): MockResponse =
        rpcResult(
            id,
            JSONObject(),
        ).setBody(
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("error", JSONObject().put("code", code).put("message", "error"))
                .toString(),
        )
}
