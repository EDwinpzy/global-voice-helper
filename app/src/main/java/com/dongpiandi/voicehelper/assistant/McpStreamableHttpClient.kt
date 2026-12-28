package com.dongpiandi.voicehelper.assistant

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class McpContent(
    val type: String,
    val text: String?,
)

data class McpToolResult(
    val content: List<McpContent>,
    val structuredContent: JSONObject?,
    val isError: Boolean,
) {
    val text: String?
        get() =
            content
                .asSequence()
                .filter { it.type == "text" }
                .mapNotNull { it.text }
                .joinToString("\n")
                .takeIf(String::isNotEmpty)
}

sealed class McpClientException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class Configuration : McpClientException(SAFE_CONFIGURATION_MESSAGE)

    class Authentication(
        val statusCode: Int,
    ) : McpClientException(SAFE_AUTHENTICATION_MESSAGE)

    class SessionExpired : McpClientException(SAFE_SESSION_EXPIRED_MESSAGE)

    class Protocol(
        cause: Throwable? = null,
    ) : McpClientException(SAFE_PROTOCOL_MESSAGE, cause)

    class Http(
        val statusCode: Int,
    ) : McpClientException(SAFE_HTTP_MESSAGE)

    class Rpc(
        val code: Int?,
    ) : McpClientException(SAFE_RPC_MESSAGE)

    class Transport(
        cause: Throwable? = null,
    ) : McpClientException(SAFE_TRANSPORT_MESSAGE, cause)

    class Timeout(
        cause: Throwable? = null,
    ) : McpClientException(SAFE_TIMEOUT_MESSAGE, cause)

    class ResponseTooLarge : McpClientException(SAFE_RESPONSE_TOO_LARGE_MESSAGE)

    companion object {
        const val SAFE_CONFIGURATION_MESSAGE = "MCP 配置无效。"
        const val SAFE_AUTHENTICATION_MESSAGE = "MCP 认证失败。"
        const val SAFE_SESSION_EXPIRED_MESSAGE = "MCP 会话已过期。"
        const val SAFE_PROTOCOL_MESSAGE = "MCP 协议响应无效。"
        const val SAFE_HTTP_MESSAGE = "MCP 服务返回异常状态。"
        const val SAFE_RPC_MESSAGE = "MCP 工具调用协议错误。"
        const val SAFE_TRANSPORT_MESSAGE = "MCP 服务连接失败。"
        const val SAFE_TIMEOUT_MESSAGE = "MCP 请求超时。"
        const val SAFE_RESPONSE_TOO_LARGE_MESSAGE = "MCP 响应过大。"
    }
}

class McpStreamableHttpClient(
    private val endpointProvider: () -> String,
    private val apiKeyProvider: () -> String,
    httpClient: OkHttpClient = OkHttpClient(),
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
) {
    constructor(
        endpoint: String,
        apiKey: String,
        httpClient: OkHttpClient = OkHttpClient(),
        requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
        maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    ) : this(
        endpointProvider = { endpoint },
        apiKeyProvider = { apiKey },
        httpClient = httpClient,
        requestTimeoutMs = requestTimeoutMs,
        maxResponseBytes = maxResponseBytes,
    )

    init {
        require(requestTimeoutMs in 1..MAX_REQUEST_TIMEOUT_MS)
        require(maxResponseBytes in 1..Int.MAX_VALUE.toLong())
    }

    private val okHttpTimeoutMs =
        requestTimeoutMs.coerceAtMost(MAX_REQUEST_TIMEOUT_MS - OKHTTP_TIMEOUT_GRACE_MS) +
            OKHTTP_TIMEOUT_GRACE_MS

    private val httpClient =
        httpClient.newBuilder()
            .connectTimeout(okHttpTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(okHttpTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(okHttpTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(okHttpTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    private val sessionMutex = Mutex()
    private val nextRequestId = AtomicLong(1L)

    @Volatile
    private var session: Session? = null

    suspend fun callTool(
        name: String,
        arguments: JSONObject = JSONObject(),
    ): McpToolResult {
        currentCoroutineContext().ensureActive()
        if (name.isBlank()) {
            throw McpClientException.Configuration()
        }

        val connection = loadConnection()
        val activeSession = ensureSession(connection)
        val requestId = nextRequestId.getAndIncrement()
        val params =
            JSONObject()
                .put("name", name)
                .put("arguments", arguments)
        val exchange =
            try {
                executeRpc(
                    connection = connection,
                    session = activeSession,
                    method = "tools/call",
                    params = params,
                    requestId = requestId,
                    allowCancellationNotification = true,
                )
            } catch (expired: McpClientException.SessionExpired) {
                clearSessionIfMatches(activeSession)
                throw expired
            }
        return parseToolResult(exchange.result)
    }

    suspend fun listTools(): List<String> {
        currentCoroutineContext().ensureActive()
        val connection = loadConnection()
        val names = mutableListOf<String>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pageCount = 0

        while (true) {
            pageCount += 1
            if (pageCount > MAX_TOOL_LIST_PAGES) {
                throw McpClientException.Protocol()
            }

            val activeSession = ensureSession(connection)
            val params = JSONObject()
            if (cursor != null) {
                params.put("cursor", cursor)
            }
            val exchange =
                try {
                    executeRpc(
                        connection = connection,
                        session = activeSession,
                        method = "tools/list",
                        params = params,
                        requestId = nextRequestId.getAndIncrement(),
                        allowCancellationNotification = true,
                    )
                } catch (expired: McpClientException.SessionExpired) {
                    clearSessionIfMatches(activeSession)
                    throw expired
                }

            val tools =
                exchange.result.optJSONArray("tools")
                    ?: throw McpClientException.Protocol()
            for (index in 0 until tools.length()) {
                val tool =
                    tools.optJSONObject(index)
                        ?: throw McpClientException.Protocol()
                val name = tool.optString("name")
                if (name.isBlank()) {
                    throw McpClientException.Protocol()
                }
                names += name
            }

            val nextCursor = exchange.result.opt("nextCursor")
            if (nextCursor == null || nextCursor == JSONObject.NULL) break
            if (nextCursor is String && nextCursor.isEmpty()) break
            if (nextCursor !is String) {
                throw McpClientException.Protocol()
            }
            if (!seenCursors.add(nextCursor)) {
                throw McpClientException.Protocol()
            }
            cursor = nextCursor
        }

        return names
    }

    private fun loadConnection(): Connection {
        val rawEndpoint =
            try {
                endpointProvider()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw McpClientException.Configuration()
            }
        val rawApiKey =
            try {
                apiKeyProvider()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw McpClientException.Configuration()
            }

        val endpoint =
            try {
                McpEndpointPolicy.normalizeEndpoint(rawEndpoint)
            } catch (_: McpEndpointException) {
                throw McpClientException.Configuration()
            }
        val apiKey = rawApiKey.trim()
        if (apiKey.isEmpty() || apiKey.any { it !in '!'..'~' }) {
            throw McpClientException.Configuration()
        }
        return Connection(
            endpoint = endpoint,
            apiKey = apiKey,
            credentialFingerprint = fingerprint(apiKey),
        )
    }

    private suspend fun ensureSession(connection: Connection): Session {
        session?.takeIf { it.matches(connection) }?.let { return it }

        return sessionMutex.withLock {
            session?.takeIf { it.matches(connection) }?.let { return@withLock it }

            val requestId = nextRequestId.getAndIncrement()
            val params =
                JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JSONObject())
                    .put(
                        "clientInfo",
                        JSONObject()
                            .put("name", CLIENT_NAME)
                            .put("version", CLIENT_VERSION),
                    )
            val exchange =
                executeRpc(
                    connection = connection,
                    session = null,
                    method = "initialize",
                    params = params,
                    requestId = requestId,
                    allowCancellationNotification = false,
                )

            val negotiatedVersion = exchange.result.optString("protocolVersion")
            if (negotiatedVersion != PROTOCOL_VERSION) {
                throw McpClientException.Protocol()
            }
            val capabilities = exchange.result.optJSONObject("capabilities")
            if (capabilities == null || capabilities.optJSONObject("tools") == null) {
                throw McpClientException.Protocol()
            }
            val sessionId = exchange.sessionId?.let(::validateSessionId)
            val initialized =
                Session(
                    id = sessionId,
                    protocolVersion = negotiatedVersion,
                    endpoint = connection.endpoint,
                    credentialFingerprint = connection.credentialFingerprint,
                )

            sendNotification(
                connection = connection,
                session = initialized,
                method = "notifications/initialized",
                params = null,
            )
            session = initialized
            initialized
        }
    }

    private suspend fun executeRpc(
        connection: Connection,
        session: Session?,
        method: String,
        params: JSONObject?,
        requestId: Long,
        allowCancellationNotification: Boolean,
    ): RpcExchange {
        val payload =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", requestId)
                .put("method", method)
        if (params != null) {
            payload.put("params", params)
        }
        val request = buildPostRequest(connection, session, payload)
        return withRequestTimeout {
            executeHttpRequest(
                request = request,
                expectedId = requestId,
                connection = connection,
                session = session,
                requestId = requestId,
                allowCancellationNotification = allowCancellationNotification,
            )
        }
    }

    private suspend fun executeHttpRequest(
        request: Request,
        expectedId: Long,
        connection: Connection,
        session: Session?,
        requestId: Long,
        allowCancellationNotification: Boolean,
    ): RpcExchange =
        suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            val requestStarted = AtomicBoolean(false)
            continuation.invokeOnCancellation {
                call.cancel()
                if (requestStarted.get() && allowCancellationNotification) {
                    sendCancellationNotification(connection, session, requestId)
                }
            }
            requestStarted.set(true)
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeFailure(ioFailure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val exchange =
                                response.use {
                                    readRpcExchange(
                                        response = it,
                                        expectedId = expectedId,
                                        hasSession = session?.id != null,
                                    )
                                }
                            if (continuation.isActive) {
                                continuation.resume(exchange)
                            }
                        } catch (error: McpClientException) {
                            continuation.resumeFailure(error)
                        } catch (error: IOException) {
                            continuation.resumeFailure(ioFailure(error))
                        } catch (error: RuntimeException) {
                            if (error is kotlinx.coroutines.CancellationException) {
                                throw error
                            }
                            continuation.resumeFailure(McpClientException.Protocol(error))
                        }
                    }
                },
            )
        }

    private fun readRpcExchange(
        response: Response,
        expectedId: Long,
        hasSession: Boolean,
    ): RpcExchange {
        val statusCode = response.code
        if (statusCode == 401 || statusCode == 403) {
            throw McpClientException.Authentication(statusCode)
        }
        if (statusCode == 404 && hasSession) {
            throw McpClientException.SessionExpired()
        }
        if (!response.isSuccessful) {
            throw McpClientException.Http(statusCode)
        }

        val sessionHeaders = response.headers("Mcp-Session-Id")
        if (sessionHeaders.size > 1) {
            throw McpClientException.Protocol()
        }
        val responseSessionId = sessionHeaders.firstOrNull()
        val contentType = response.header("Content-Type")?.toMediaTypeOrNull()
        val body = response.body ?: throw McpClientException.Protocol()
        val envelope =
            when {
                contentType?.type == "application" && contentType.subtype == "json" ->
                    parseJsonResponse(readBoundedUtf8(body), expectedId)
                contentType?.type == "text" && contentType.subtype == "event-stream" ->
                    parseSseResponse(body, expectedId)
                else -> throw McpClientException.Protocol()
            }

        val error = envelope.optJSONObject("error")
        if (error != null) {
            throw McpClientException.Rpc(error.optRpcCode())
        }
        val result = envelope.optJSONObject("result") ?: throw McpClientException.Protocol()
        return RpcExchange(result, responseSessionId)
    }

    private suspend fun sendNotification(
        connection: Connection,
        session: Session,
        method: String,
        params: JSONObject?,
    ) {
        val payload =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", method)
        if (params != null) {
            payload.put("params", params)
        }
        val request = buildPostRequest(connection, session, payload)
        withRequestTimeout {
            executeNotificationRequest(request, hasSession = session.id != null)
        }
    }

    private suspend fun executeNotificationRequest(
        request: Request,
        hasSession: Boolean,
    ) {
        suspendCancellableCoroutine<Unit> { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeFailure(ioFailure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use {
                                when {
                                    it.code == 401 || it.code == 403 ->
                                        throw McpClientException.Authentication(it.code)
                                    it.code == 404 && hasSession ->
                                        throw McpClientException.SessionExpired()
                                    it.code !in setOf(200, 202, 204) ->
                                        throw McpClientException.Http(it.code)
                                    else -> Unit
                                }
                            }
                            if (continuation.isActive) {
                                continuation.resume(Unit)
                            }
                        } catch (error: McpClientException) {
                            continuation.resumeFailure(error)
                        } catch (error: RuntimeException) {
                            if (error is kotlinx.coroutines.CancellationException) {
                                throw error
                            }
                            continuation.resumeFailure(McpClientException.Protocol(error))
                        }
                    }
                },
            )
        }
    }

    private fun buildPostRequest(
        connection: Connection,
        session: Session?,
        payload: JSONObject,
    ): Request =
        Request.Builder()
            .url(connection.endpoint)
            .header("Accept", ACCEPT_HEADER)
            .header("Authorization", "Bearer ${connection.apiKey}")
            .apply {
                if (session != null) {
                    session.id?.let { header("Mcp-Session-Id", it) }
                    header("MCP-Protocol-Version", session.protocolVersion)
                }
            }
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

    private fun sendCancellationNotification(
        connection: Connection,
        session: Session?,
        requestId: Long,
    ) {
        if (session == null) return
        val payload =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "notifications/cancelled")
                .put(
                    "params",
                    JSONObject()
                        .put("requestId", requestId)
                        .put("reason", CANCELLED_REASON),
                )
        val request =
            try {
                buildPostRequest(connection, session, payload)
            } catch (_: Exception) {
                return
            }
        try {
            httpClient.newCall(request).enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) = Unit

                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                    }
                },
            )
        } catch (_: RuntimeException) {
            return
        }
    }

    private fun parseJsonResponse(
        text: String,
        expectedId: Long,
    ): JSONObject {
        val root =
            try {
                JSONObject(text)
            } catch (error: JSONException) {
                throw McpClientException.Protocol(error)
            }
        validateResponseEnvelope(root, expectedId)
        return root
    }

    private fun parseSseResponse(
        body: ResponseBody,
        expectedId: Long,
    ): JSONObject {
        val parser = SseParser(body.source(), maxResponseBytes)
        while (true) {
            val data = parser.nextEventData() ?: break
            val root =
                try {
                    JSONObject(data)
                } catch (error: JSONException) {
                    throw McpClientException.Protocol(error)
                }
            if (root.optString("jsonrpc") != "2.0") {
                throw McpClientException.Protocol()
            }
            if (matchesId(root.opt("id"), expectedId)) {
                validateResponseEnvelope(root, expectedId)
                return root
            }
        }
        throw McpClientException.Protocol()
    }

    private fun validateResponseEnvelope(
        root: JSONObject,
        expectedId: Long,
    ) {
        if (root.optString("jsonrpc") != "2.0") {
            throw McpClientException.Protocol()
        }
        if (!matchesId(root.opt("id"), expectedId)) {
            throw McpClientException.Protocol()
        }
        val hasResult = root.has("result")
        val hasError = root.has("error")
        if (hasResult == hasError) {
            throw McpClientException.Protocol()
        }
    }

    private fun parseToolResult(result: JSONObject): McpToolResult {
        val isError =
            when (val raw = result.opt("isError")) {
                null, JSONObject.NULL -> false
                is Boolean -> raw
                else -> throw McpClientException.Protocol()
            }
        val content =
            when (val rawContent = result.opt("content")) {
                null, JSONObject.NULL -> emptyList()
                is JSONArray -> parseContent(rawContent)
                else -> throw McpClientException.Protocol()
            }
        val structuredContent =
            when (val rawStructured = result.opt("structuredContent")) {
                null, JSONObject.NULL -> null
                is JSONObject -> rawStructured
                else -> throw McpClientException.Protocol()
            }
        return McpToolResult(
            content = content,
            structuredContent = structuredContent,
            isError = isError,
        )
    }

    private fun parseContent(array: JSONArray): List<McpContent> {
        val content = mutableListOf<McpContent>()
        for (index in 0 until array.length()) {
            val item =
                array.optJSONObject(index)
                    ?: throw McpClientException.Protocol()
            val type = item.optString("type")
            if (type.isBlank()) {
                throw McpClientException.Protocol()
            }
            val text =
                when (val rawText = item.opt("text")) {
                    null, JSONObject.NULL -> null
                    is String -> rawText
                    else -> throw McpClientException.Protocol()
                }
            content += McpContent(type, text)
        }
        return content
    }

    private fun readBoundedUtf8(body: ResponseBody): String {
        val declaredLength = body.contentLength()
        if (declaredLength > maxResponseBytes) {
            throw McpClientException.ResponseTooLarge()
        }

        val source = body.source()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = source.read(buffer, 0, buffer.size)
            if (read == -1) break
            if (output.size().toLong() + read > maxResponseBytes) {
                throw McpClientException.ResponseTooLarge()
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray().toString(Charsets.UTF_8)
    }

    private fun validateSessionId(raw: String): String {
        if (raw.isEmpty() || raw.any { it.code !in 0x21..0x7E }) {
            throw McpClientException.Protocol()
        }
        return raw
    }

    private fun clearSessionIfMatches(expired: Session) {
        synchronized(this) {
            if (session === expired) {
                session = null
            }
        }
    }

    private suspend fun <T> withRequestTimeout(block: suspend () -> T): T =
        try {
            withTimeout(requestTimeoutMs) { block() }
        } catch (timeout: TimeoutCancellationException) {
            throw McpClientException.Timeout(timeout)
        }

    private fun ioFailure(error: IOException): McpClientException =
        if (error is InterruptedIOException) {
            McpClientException.Timeout(error)
        } else {
            McpClientException.Transport(error)
        }

    private fun matchesId(
        actual: Any?,
        expected: Long,
    ): Boolean =
        when (actual) {
            is Number -> actual.toLong() == expected
            is String -> actual == expected.toString()
            else -> false
        }

    private fun JSONObject.optRpcCode(): Int? =
        when (val raw = opt("code")) {
            is Number -> raw.toInt()
            else -> null
        }

    private fun fingerprint(apiKey: String): String =
        Base64
            .getEncoder()
            .encodeToString(
                MessageDigest
                    .getInstance("SHA-256")
                    .digest(apiKey.toByteArray(Charsets.UTF_8)),
            )

    private fun <T> CancellableContinuation<T>.resumeFailure(error: Throwable) {
        if (isActive) {
            resumeWithException(error)
        }
    }

    private class Connection(
        val endpoint: String,
        val apiKey: String,
        val credentialFingerprint: String,
    ) {
        override fun toString(): String =
            "McpConnection(endpoint=<redacted>, apiKey=<redacted>)"
    }

    private class Session(
        val id: String?,
        val protocolVersion: String,
        val endpoint: String,
        val credentialFingerprint: String,
    ) {
        fun matches(connection: Connection): Boolean =
            endpoint == connection.endpoint &&
                credentialFingerprint == connection.credentialFingerprint
    }

    private class RpcExchange(
        val result: JSONObject,
        val sessionId: String?,
    )

    private class SseParser(
        private val source: BufferedSource,
        private val maxBytes: Long,
    ) {
        private var consumedBytes = 0L
        private var firstLine = true

        fun nextEventData(): String? {
            val data = StringBuilder()
            var eventType: String? = null
            while (true) {
                val line = readLine() ?: return null
                if (line.isEmpty()) {
                    if (data.isNotEmpty() && (eventType.isNullOrEmpty() || eventType == "message")) {
                        return data.toString().removeSuffix("\n")
                    }
                    data.setLength(0)
                    eventType = null
                    continue
                }
                if (line.startsWith(":")) continue

                val colonIndex = line.indexOf(':')
                val field: String
                var value: String
                if (colonIndex < 0) {
                    field = line
                    value = ""
                } else {
                    field = line.substring(0, colonIndex)
                    value = line.substring(colonIndex + 1)
                    if (value.startsWith(" ")) {
                        value = value.substring(1)
                    }
                }
                when (field) {
                    "data" -> data.append(value).append('\n')
                    "event" -> eventType = value
                    "id", "retry" -> Unit
                }
            }
        }

        private fun readLine(): String? {
            val output = ByteArrayOutputStream()
            var sawAnyByte = false
            while (true) {
                val byte =
                    try {
                        source.readByte()
                    } catch (_: EOFException) {
                        if (!sawAnyByte) return null
                        break
                    }
                sawAnyByte = true
                consumedBytes += 1
                if (consumedBytes > maxBytes) {
                    throw McpClientException.ResponseTooLarge()
                }
                if (byte == '\n'.code.toByte()) {
                    break
                }
                output.write(byte.toInt())
            }

            var bytes = output.toByteArray()
            if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                bytes = bytes.copyOf(bytes.size - 1)
            }
            var line = bytes.toString(Charsets.UTF_8)
            if (firstLine) {
                firstLine = false
                if (line.startsWith('\uFEFF')) {
                    line = line.substring(1)
                }
            }
            return line
        }
    }

    companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        const val CLIENT_NAME = "global-voice-helper"
        const val CLIENT_VERSION = "1.0"
        const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
        const val DEFAULT_MAX_RESPONSE_BYTES = 1_048_576L
        const val MAX_REQUEST_TIMEOUT_MS = 600_000L

        private const val OKHTTP_TIMEOUT_GRACE_MS = 1_000L
        private const val MAX_TOOL_LIST_PAGES = 20
        private const val ACCEPT_HEADER = "application/json, text/event-stream"
        private const val CANCELLED_REASON = "cancelled"
        private const val BUFFER_SIZE = 8 * 1024

        private val JSON_MEDIA_TYPE: MediaType = "application/json; charset=utf-8".toMediaType()
    }
}
