package com.dongpiandi.voicehelper.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantRoutePolicyTest {
    @Test
    fun missingRouteDefaultsToCurrentApi() {
        assertEquals(AssistantRoute.CURRENT_API, AssistantRoutePolicy.fromStored(null))
    }

    @Test
    fun unknownRouteValuesDefaultToCurrentApi() {
        listOf("", "UNKNOWN", "current_api", "PC_CODEX ").forEach { stored ->
            assertEquals(
                "stored=$stored",
                AssistantRoute.CURRENT_API,
                AssistantRoutePolicy.fromStored(stored),
            )
        }
    }

    @Test
    fun storedPcCodexRouteIsRestored() {
        assertEquals(
            AssistantRoute.PC_CODEX,
            AssistantRoutePolicy.fromStored(AssistantRoute.PC_CODEX.name),
        )
    }

    @Test
    fun currentApiConfigDescriptionRedactsPrivateValues() {
        val description =
            AssistantConfig(
                baseUrl = "https://private.example.invalid/secret-path",
                apiKey = "private-api-key",
                systemPrompt = "private system prompt",
            ).toString()

        assertFalse(description.contains("private.example.invalid"))
        assertFalse(description.contains("private-api-key"))
        assertFalse(description.contains("private system prompt"))
        assertTrue(description.contains("<redacted>"))
        assertTrue(description.contains("<set>"))
    }

    @Test
    fun codexMcpConfigDescriptionRedactsEndpointAndToken() {
        val description =
            CodexMcpConfig(
                endpoint = "http://192.168.1.50:8765/private-mcp",
                accessToken = "private-codex-token",
            ).toString()

        assertFalse(description.contains("192.168.1.50"))
        assertFalse(description.contains("private-mcp"))
        assertFalse(description.contains("private-codex-token"))
        assertTrue(description.contains("endpoint=<redacted>"))
        assertTrue(description.contains("accessToken=<redacted>"))
    }

    @Test
    fun codexAccessTokenRequiresNonBlankPrintableAscii() {
        val usable = listOf("!", "~", "abc-123_!~", "  token-with-spaces  ")
        usable.forEach { token ->
            assertTrue("token=$token", AssistantConfigPolicy.isCodexAccessTokenUsable(token))
        }

        val rejected = listOf("", "   ", "line\nbreak", "令牌", "token\u0000")
        rejected.forEach { token ->
            assertFalse("token=$token", AssistantConfigPolicy.isCodexAccessTokenUsable(token))
        }
    }

    @Test
    fun apiKeyAllowsEmptyButRejectsUnprintableCharacters() {
        assertTrue(AssistantConfigPolicy.isApiKeyUsable(""))
        assertTrue(AssistantConfigPolicy.isApiKeyUsable("abc-123_!~"))
        assertFalse(AssistantConfigPolicy.isApiKeyUsable("line\nbreak"))
        assertFalse(AssistantConfigPolicy.isApiKeyUsable("令牌"))
    }

    @Test
    fun requireUsableCodexAccessTokenRejectsInvalidValueWithoutEchoingIt() {
        AssistantConfigPolicy.requireUsableCodexAccessToken("valid-token")

        val privateToken = "private\u0000token"
        val error =
            assertThrows(AssistantConfigurationException::class.java) {
                AssistantConfigPolicy.requireUsableCodexAccessToken(privateToken)
            }
        assertEquals("语音助手配置无效。", error.message)
        assertFalse(error.message.orEmpty().contains("private"))
    }
}
