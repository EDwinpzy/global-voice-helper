package com.dongpiandi.voicehelper.assistant

import okhttp3.OkHttpClient

data class CodexMcpConnectionTestResult(
    val ok: Boolean,
    val message: String,
)

class CodexMcpConnectionTester(
    private val configProvider: () -> CodexMcpConfig,
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    constructor(configStore: AssistantConfigStore) : this({ configStore.getCodexMcpConfig() })

    suspend fun test(): CodexMcpConnectionTestResult {
        val config =
            try {
                configProvider()
            } catch (_: AssistantConfigurationException) {
                return CodexMcpConnectionTestResult(false, SAFE_CONFIGURATION_MESSAGE)
            }
        val endpoint =
            try {
                McpEndpointPolicy.normalizeEndpoint(config.endpoint)
            } catch (_: McpEndpointException) {
                return CodexMcpConnectionTestResult(false, SAFE_CONFIGURATION_MESSAGE)
            }
        if (!AssistantConfigPolicy.isCodexAccessTokenUsable(config.accessToken)) {
            return CodexMcpConnectionTestResult(false, SAFE_CONFIGURATION_MESSAGE)
        }

        val transport =
            McpStreamableHttpClient(
                endpoint = endpoint,
                apiKey = config.accessToken,
                httpClient = httpClient,
                requestTimeoutMs = REQUEST_TIMEOUT_MS,
            )
        return try {
            val available = transport.listTools().toSet()
            val expected = CodexMcpToolNames.forEndpoint(endpoint)
            if (expected.all(available::contains)) {
                CodexMcpConnectionTestResult(true, "电脑 Codex 插件连接成功。")
            } else {
                CodexMcpConnectionTestResult(false, SAFE_MISSING_TOOLS_MESSAGE)
            }
        } catch (error: McpClientException) {
            CodexMcpConnectionTestResult(
                ok = false,
                message =
                    when (error) {
                        is McpClientException.Configuration -> SAFE_CONFIGURATION_MESSAGE
                        is McpClientException.Authentication -> SAFE_AUTH_MESSAGE
                        is McpClientException.Timeout -> SAFE_TIMEOUT_MESSAGE
                        else -> SAFE_UNAVAILABLE_MESSAGE
                    },
            )
        }
    }

    companion object {
        const val REQUEST_TIMEOUT_MS = 10_000L
        const val SAFE_CONFIGURATION_MESSAGE = "请先填写有效的 MCP 地址和访问令牌。"
        const val SAFE_AUTH_MESSAGE = "认证失败，请检查 Magpie MCP 访问令牌。"
        const val SAFE_TIMEOUT_MESSAGE = "连接电脑超时，请检查局域网和防火墙。"
        const val SAFE_UNAVAILABLE_MESSAGE =
            "无法连接电脑 Magpie，请检查地址、防火墙和插件是否启用。"
        const val SAFE_MISSING_TOOLS_MESSAGE =
            "已连接 Magpie，但未找到 voice-codex 三个工具，请启用 tools 插件并安装 voice-codex。"
    }
}
