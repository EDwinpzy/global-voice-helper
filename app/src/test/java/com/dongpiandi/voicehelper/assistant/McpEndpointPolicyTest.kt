package com.dongpiandi.voicehelper.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class McpEndpointPolicyTest {
    @Test
    fun aggregateAndPluginEndpointsAreNormalized() {
        assertEquals(
            "http://192.168.50.20:3425/mcp/magpie/tools",
            McpEndpointPolicy.normalizeEndpoint(
                "  http://192.168.50.20:3425/mcp/magpie/tools/  ",
            ),
        )
        assertEquals(
            "http://localhost:3425/mcp/magpie/tools/voice-helper",
            McpEndpointPolicy.normalizeEndpoint(
                "http://LOCALHOST:3425/mcp/magpie/tools/voice-helper/",
            ),
        )
        assertEquals(
            "https://magpie.example/mcp/magpie/tools/voice-helper",
            McpEndpointPolicy.normalizeEndpoint(
                "https://magpie.example/mcp/magpie/tools/voice-helper",
            ),
        )
        assertEquals(
            "http://[::1]:3425/mcp/magpie/tools",
            McpEndpointPolicy.normalizeEndpoint(
                "http://[::1]:3425/mcp/magpie/tools",
            ),
        )
    }

    @Test
    fun invalidEndpointsAreRejected() {
        val invalid =
            listOf(
                "",
                "   ",
                "ftp://192.168.50.20:3425/mcp/magpie/tools",
                "http://192.168.50.20:3425/v1/responses",
                "http://192.168.50.20:3425/mcp/magpie/toolsx",
                "http://user:secret@192.168.50.20:3425/mcp/magpie/tools",
                "http://192.168.50.20:3425/mcp/magpie/tools?key=secret",
                "http://192.168.50.20:3425/mcp/magpie/tools#fragment",
                "not a url",
            )

        invalid.forEach { endpoint ->
            assertFalse(endpoint, McpEndpointPolicy.isValid(endpoint))
            try {
                McpEndpointPolicy.normalizeEndpoint(endpoint)
                fail("Expected rejection for $endpoint")
            } catch (error: McpEndpointException) {
                assertEquals(
                    McpEndpointPolicy.INVALID_ENDPOINT_MESSAGE,
                    error.message,
                )
            }
        }
    }

    @Test
    fun bareComputerOriginExpandsToMagpieToolsEndpoint() {
        assertEquals(
            "http://192.168.50.20:3425/mcp/magpie/tools",
            McpEndpointPolicy.normalizeEndpoint("http://192.168.50.20:3425"),
        )
        assertEquals(
            "http://192.168.50.20:3425/mcp/magpie/tools",
            McpEndpointPolicy.normalizeEndpoint("http://192.168.50.20:3425/"),
        )
    }

    @Test
    fun policyConstantsMatchMagpiePluginToolsRoute() {
        assertEquals("/mcp/magpie/tools", McpEndpointPolicy.MCP_PATH_PREFIX)
        assertTrue(
            McpEndpointPolicy.isValid(
                "http://127.0.0.1:3425/mcp/magpie/tools/magpie-voice-helper",
            ),
        )
    }
}
