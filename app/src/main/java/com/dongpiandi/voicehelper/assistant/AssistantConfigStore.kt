package com.dongpiandi.voicehelper.assistant

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class AssistantConfig(
    val baseUrl: String,
    val apiKey: String,
    val systemPrompt: String?,
) {
    override fun toString(): String =
        "AssistantConfig(baseUrl=<redacted>, apiKey=<redacted>, " +
            "systemPrompt=${if (systemPrompt.isNullOrBlank()) "<unset>" else "<set>"})"
}

enum class AssistantRoute {
    CURRENT_API,
    PC_CODEX,
}

class CodexMcpConfig(
    val endpoint: String,
    val accessToken: String,
) {
    override fun toString(): String =
        "CodexMcpConfig(endpoint=<redacted>, accessToken=<redacted>)"
}

internal object AssistantRoutePolicy {
    fun fromStored(raw: String?): AssistantRoute =
        when (raw) {
            AssistantRoute.PC_CODEX.name -> AssistantRoute.PC_CODEX
            else -> AssistantRoute.CURRENT_API
        }
}

internal object AssistantConfigPolicy {
    private const val INVALID_CONFIGURATION = "语音助手配置无效。"

    fun isApiKeyUsable(apiKey: String): Boolean {
        val trimmed = apiKey.trim()
        return trimmed.isEmpty() || trimmed.all { it in '!'..'~' }
    }

    fun requireUsableApiKey(apiKey: String) {
        if (!isApiKeyUsable(apiKey)) {
            throw AssistantConfigurationException(INVALID_CONFIGURATION)
        }
    }

    fun isCodexAccessTokenUsable(accessToken: String): Boolean {
        val trimmed = accessToken.trim()
        return trimmed.isNotEmpty() && trimmed.all { it in '!'..'~' }
    }

    fun requireUsableCodexAccessToken(accessToken: String) {
        if (!isCodexAccessTokenUsable(accessToken)) {
            throw AssistantConfigurationException(INVALID_CONFIGURATION)
        }
    }
}

class AssistantConfigStore(
    context: Context,
) {
    private val appContext = context.applicationContext
    @Volatile
    private var preferences: SharedPreferences? = null

    fun get(): AssistantConfig {
        return try {
            val stored = openPreferences()
            AssistantConfig(
                baseUrl = stored.getString(KEY_BASE_URL, "").orEmpty(),
                apiKey = stored.getString(KEY_API_KEY, "").orEmpty(),
                systemPrompt = stored.getString(KEY_SYSTEM_PROMPT, null),
            )
        } catch (_: Exception) {
            throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
        }
    }

    fun getRoute(): AssistantRoute {
        return try {
            AssistantRoutePolicy.fromStored(openPreferences().getString(KEY_ASSISTANT_ROUTE, null))
        } catch (_: Exception) {
            throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
        }
    }

    fun getCodexMcpConfig(): CodexMcpConfig {
        return try {
            val stored = openPreferences()
            CodexMcpConfig(
                endpoint = stored.getString(KEY_CODEX_MCP_ENDPOINT, "").orEmpty(),
                accessToken = stored.getString(KEY_CODEX_MCP_TOKEN, "").orEmpty(),
            )
        } catch (_: Exception) {
            throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
        }
    }

    fun save(
        baseUrl: String,
        apiKey: String,
        systemPrompt: String? = null,
    ) {
        val normalizedBaseUrl = ChatEndpointPolicy.normalizeBaseUrl(baseUrl)
        AssistantConfigPolicy.requireUsableApiKey(apiKey)
        val normalizedPrompt = systemPrompt?.trim()?.takeIf(String::isNotEmpty)
        val saved =
            try {
                openPreferences()
                    .edit()
                    .putString(KEY_BASE_URL, normalizedBaseUrl)
                    .putString(KEY_API_KEY, apiKey.trim())
                    .apply {
                        if (normalizedPrompt == null) {
                            remove(KEY_SYSTEM_PROMPT)
                        } else {
                            putString(KEY_SYSTEM_PROMPT, normalizedPrompt)
                        }
                    }
                    .commit()
            } catch (_: Exception) {
                false
            }
        if (!saved) {
            throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
        }
    }

    fun saveRoute(route: AssistantRoute) {
        val saved =
            try {
                openPreferences()
                    .edit()
                    .putString(KEY_ASSISTANT_ROUTE, route.name)
                    .commit()
            } catch (_: Exception) {
                false
            }
        if (!saved) {
            throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
        }
    }

    fun saveCodexMcpConfig(
        endpoint: String,
        accessToken: String,
    ) {
        val normalizedEndpoint =
            try {
                McpEndpointPolicy.normalizeEndpoint(endpoint)
            } catch (_: McpEndpointException) {
                throw AssistantConfigurationException(INVALID_CONFIGURATION)
            }
        AssistantConfigPolicy.requireUsableCodexAccessToken(accessToken)
        val saved =
            try {
                openPreferences()
                    .edit()
                    .putString(KEY_CODEX_MCP_ENDPOINT, normalizedEndpoint)
                    .putString(KEY_CODEX_MCP_TOKEN, accessToken.trim())
                    .commit()
            } catch (_: Exception) {
                false
            }
        if (!saved) {
            throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
        }
    }

    fun isConfigured(): Boolean = isConfigured(getRoute())

    fun isConfigured(route: AssistantRoute): Boolean =
        try {
            when (route) {
                AssistantRoute.CURRENT_API -> {
                    val config = get()
                    ChatEndpointPolicy.isValid(config.baseUrl) &&
                        AssistantConfigPolicy.isApiKeyUsable(config.apiKey)
                }
                AssistantRoute.PC_CODEX -> {
                    val config = getCodexMcpConfig()
                    McpEndpointPolicy.isValid(config.endpoint) &&
                        AssistantConfigPolicy.isCodexAccessTokenUsable(config.accessToken)
                }
            }
        } catch (_: AssistantConfigurationException) {
            false
        }

    fun clear() {
        val cleared =
            try {
                openPreferences().edit().clear().commit()
            } catch (_: Exception) {
                false
            }
        if (!cleared) {
            throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
        }
    }

    private fun openPreferences(): SharedPreferences {
        preferences?.let { return it }
        synchronized(this) {
            preferences?.let { return it }
            return try {
                val masterKey =
                    MasterKey.Builder(appContext)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                EncryptedSharedPreferences.create(
                    appContext,
                    PREFERENCES_FILE,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                ).also { preferences = it }
            } catch (_: Exception) {
                throw AssistantConfigurationException(STORAGE_UNAVAILABLE)
            }
        }
    }

    private companion object {
        const val PREFERENCES_FILE = "assistant_secure_config"
        const val KEY_BASE_URL = "base_url"
        const val KEY_API_KEY = "api_key"
        const val KEY_SYSTEM_PROMPT = "system_prompt"
        const val KEY_ASSISTANT_ROUTE = "assistant_route"
        const val KEY_CODEX_MCP_ENDPOINT = "codex_mcp_endpoint"
        const val KEY_CODEX_MCP_TOKEN = "codex_mcp_token"
        const val INVALID_CONFIGURATION = "语音助手配置无效。"
        const val STORAGE_UNAVAILABLE = "语音助手安全配置不可用。"
    }
}
