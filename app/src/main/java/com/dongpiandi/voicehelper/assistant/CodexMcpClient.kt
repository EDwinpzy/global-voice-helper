package com.dongpiandi.voicehelper.assistant

import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal object CodexMcpToolNames {
    const val START = "voice_codex_start"
    const val GET = "voice_codex_get"
    const val CANCEL = "voice_codex_cancel"

    fun forEndpoint(endpoint: String): List<String> {
        val path =
            endpoint
                .toHttpUrlOrNull()
                ?.encodedPath
                .orEmpty()
                .trimEnd('/')
        val prefix =
            if (path.endsWith("/voice-codex")) {
                ""
            } else {
                "voice-codex_"
            }
        return listOf("$prefix$START", "$prefix$GET", "$prefix$CANCEL")
    }
}

class CodexMcpClient(
    private val configProvider: () -> CodexMcpConfig,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val requestIdProvider: () -> String = { UUID.randomUUID().toString() },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
) : AssistantClient {
    constructor(
        configStore: AssistantConfigStore,
        httpClient: OkHttpClient = OkHttpClient(),
    ) : this({ configStore.getCodexMcpConfig() }, httpClient)

    init {
        require(pollIntervalMs > 0L)
        require(totalTimeoutMs > 0L)
    }

    override suspend fun complete(
        userPrompt: String,
        history: List<ConversationTurn>,
    ): ChatResult {
        if (userPrompt.isBlank()) {
            return ChatResult(OpenAiChatClient.SAFE_EMPTY_PROMPT_MESSAGE, "")
        }

        val config =
            try {
                configProvider()
            } catch (_: AssistantConfigurationException) {
                return ChatResult(SAFE_CONFIGURATION_MESSAGE, "")
            }
        val endpoint =
            try {
                McpEndpointPolicy.normalizeEndpoint(config.endpoint)
            } catch (_: McpEndpointException) {
                return ChatResult(SAFE_CONFIGURATION_MESSAGE, "")
            }
        if (!AssistantConfigPolicy.isCodexAccessTokenUsable(config.accessToken)) {
            return ChatResult(SAFE_CONFIGURATION_MESSAGE, "")
        }

        currentCoroutineContext().ensureActive()
        val requestId = requestIdProvider()
        val toolNames = CodexMcpToolNames.forEndpoint(endpoint)
        val transport =
            McpStreamableHttpClient(
                endpoint = endpoint,
                apiKey = config.accessToken,
                httpClient = httpClient,
                requestTimeoutMs = REQUEST_TIMEOUT_MS,
            )
        var startAttempted = false

        return try {
            val terminal =
                withTimeoutOrNull(totalTimeoutMs) {
                    startAttempted = true
                    val started =
                        transport.callTool(
                            toolNames[0],
                            JSONObject()
                                .put("requestId", requestId)
                                .put("prompt", userPrompt)
                                .put("history", encodeHistory(history)),
                        )
                    if (started.isError) {
                        return@withTimeoutOrNull CodexTaskState(STATUS_REJECTED, null, null)
                    }
                    awaitTerminalState(
                        transport = transport,
                        toolName = toolNames[1],
                        requestId = requestId,
                    )
                }
            if (terminal == null) {
                cancelBestEffort(transport, toolNames[2], requestId)
                ChatResult(SAFE_TIMEOUT_MESSAGE, "")
            } else {
                mapTerminalState(terminal)
            }
        } catch (cancelled: CancellationException) {
            if (startAttempted) cancelBestEffort(transport, toolNames[2], requestId)
            throw cancelled
        } catch (error: McpClientException) {
            if (
                startAttempted &&
                error !is McpClientException.Authentication &&
                error !is McpClientException.Configuration
            ) {
                cancelBestEffort(transport, toolNames[2], requestId)
            }
            ChatResult(mapClientError(error), "")
        } catch (_: JSONException) {
            if (startAttempted) cancelBestEffort(transport, toolNames[2], requestId)
            ChatResult(SAFE_UNAVAILABLE_MESSAGE, "")
        } catch (_: CodexTaskProtocolException) {
            if (startAttempted) cancelBestEffort(transport, toolNames[2], requestId)
            ChatResult(SAFE_UNAVAILABLE_MESSAGE, "")
        }
    }

    private suspend fun awaitTerminalState(
        transport: McpStreamableHttpClient,
        toolName: String,
        requestId: String,
    ): CodexTaskState {
        var consecutiveFailures = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val result =
                try {
                    transport.callTool(
                        toolName,
                        JSONObject().put("requestId", requestId),
                    )
                } catch (error: McpClientException) {
                    if (
                        error is McpClientException.Authentication ||
                        error is McpClientException.Configuration
                    ) {
                        throw error
                    }
                    consecutiveFailures += 1
                    if (consecutiveFailures >= MAX_POLL_FAILURES) throw error
                    delay(pollIntervalMs)
                    continue
                }
            consecutiveFailures = 0
            val state =
                parseTaskState(
                    result,
                )
            when (state.status) {
                STATUS_QUEUED,
                STATUS_RUNNING,
                -> delay(pollIntervalMs)
                STATUS_SUCCEEDED,
                STATUS_COMPLETED,
                STATUS_FAILED,
                STATUS_CANCELLED,
                STATUS_TIMED_OUT,
                STATUS_INTERRUPTED,
                -> return state
                else -> throw CodexTaskProtocolException()
            }
        }
    }

    private fun parseTaskState(result: McpToolResult): CodexTaskState {
        if (result.isError) throw CodexTaskProtocolException()
        val payload =
            result.structuredContent
                ?: result.text?.let { JSONObject(it) }
                ?: throw CodexTaskProtocolException()
        val status =
            payload
                .optString("status")
                .trim()
                .lowercase(Locale.ROOT)
        if (status.isEmpty()) throw CodexTaskProtocolException()
        return CodexTaskState(
            status = status,
            answer = payload.optNonBlankString("answer"),
            errorCode = payload.optNonBlankString("errorCode"),
        )
    }

    private fun mapTerminalState(state: CodexTaskState): ChatResult {
        if (state.status == STATUS_REJECTED) return ChatResult(SAFE_REJECTED_MESSAGE, "")
        if (state.status != STATUS_SUCCEEDED && state.status != STATUS_COMPLETED) {
            val message =
                when (state.status) {
                    STATUS_TIMED_OUT -> SAFE_TIMEOUT_MESSAGE
                    STATUS_CANCELLED -> SAFE_CANCELLED_MESSAGE
                    else ->
                        when (state.errorCode) {
                            ERROR_QUEUE_FULL,
                            ERROR_REQUEST_CONFLICT,
                            ERROR_INVALID_ARGUMENTS,
                            ERROR_JOB_NOT_FOUND,
                            -> SAFE_REJECTED_MESSAGE
                            else -> SAFE_UNAVAILABLE_MESSAGE
                        }
                }
            return ChatResult(message, "")
        }
        val answer =
            state.answer
                ?.let(AssistantAnswerFormatter::format)
                .orEmpty()
        if (answer.isBlank()) return ChatResult(SAFE_UNAVAILABLE_MESSAGE, "")
        return ChatResult(
            answer = answer,
            model = MODEL,
            usedWebSearch = false,
            action = null,
        )
    }

    private fun mapClientError(error: McpClientException): String =
        when (error) {
            is McpClientException.Configuration -> SAFE_CONFIGURATION_MESSAGE
            is McpClientException.Authentication -> SAFE_AUTH_MESSAGE
            is McpClientException.Timeout -> SAFE_TIMEOUT_MESSAGE
            else -> SAFE_UNAVAILABLE_MESSAGE
        }

    private suspend fun cancelBestEffort(
        transport: McpStreamableHttpClient,
        toolName: String,
        requestId: String,
    ) {
        try {
            withContext(NonCancellable) {
                withTimeoutOrNull(CANCEL_TIMEOUT_MS) {
                    runCatching {
                        transport.callTool(
                            toolName,
                            JSONObject().put("requestId", requestId),
                        )
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun encodeHistory(history: List<ConversationTurn>): JSONArray {
        val encoded = JSONArray()
        history.forEach { turn ->
            encoded.put(
                JSONObject()
                    .put("user", turn.user)
                    .put("assistant", turn.assistant),
            )
        }
        return encoded
    }

    private fun JSONObject.optNonBlankString(key: String): String? =
        when (val value = opt(key)) {
            is String -> value.trim().takeIf(String::isNotEmpty)
            else -> null
        }

    private data class CodexTaskState(
        val status: String,
        val answer: String?,
        val errorCode: String?,
    )

    private class CodexTaskProtocolException : Exception()

    companion object {
        const val MODEL = "group/global-voice-helper"
        const val DEFAULT_POLL_INTERVAL_MS = 750L
        const val DEFAULT_TOTAL_TIMEOUT_MS = 120_000L
        const val REQUEST_TIMEOUT_MS = 15_000L
        const val CANCEL_TIMEOUT_MS = 3_000L

        const val SAFE_CONFIGURATION_MESSAGE = "电脑 Codex 尚未配置完整。"
        const val SAFE_AUTH_MESSAGE = "电脑 Codex 认证失败，请检查 Magpie 访问令牌。"
        const val SAFE_TIMEOUT_MESSAGE = "电脑 Codex 执行超时，任务可能尚未停止。"
        const val SAFE_CANCELLED_MESSAGE = "电脑 Codex 任务已取消。"
        const val SAFE_UNAVAILABLE_MESSAGE = "电脑 Codex 暂时不可用，请稍后再试。"
        const val SAFE_REJECTED_MESSAGE = "电脑 Codex 当前任务较多或请求参数有误，请稍后再试。"

        private const val MAX_POLL_FAILURES = 3
        private const val ERROR_QUEUE_FULL = "VOICE_CODEX_QUEUE_FULL"
        private const val ERROR_REQUEST_CONFLICT = "REQUEST_ID_CONFLICT"
        private const val ERROR_INVALID_ARGUMENTS = "INVALID_ARGUMENTS"
        private const val ERROR_JOB_NOT_FOUND = "JOB_NOT_FOUND"
        private const val STATUS_QUEUED = "queued"
        private const val STATUS_REJECTED = "rejected"
        private const val STATUS_RUNNING = "running"
        private const val STATUS_SUCCEEDED = "succeeded"
        private const val STATUS_COMPLETED = "completed"
        private const val STATUS_FAILED = "failed"
        private const val STATUS_CANCELLED = "cancelled"
        private const val STATUS_TIMED_OUT = "timed_out"
        private const val STATUS_INTERRUPTED = "interrupted"
    }
}
