package com.dongpiandi.voicehelper.assistant

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class McpEndpointException internal constructor(
    message: String,
) : Exception(message)

object McpEndpointPolicy {
    const val MCP_PATH_PREFIX = "/mcp/magpie/tools"
    const val INVALID_ENDPOINT_MESSAGE = "MCP 地址无效。"

    fun normalizeEndpoint(raw: String): String {
        val candidate = raw.trim()
        if (
            candidate.isEmpty() ||
            candidate.contains('?') ||
            candidate.contains('#')
        ) {
            throw McpEndpointException(INVALID_ENDPOINT_MESSAGE)
        }

        val parsed =
            candidate.toHttpUrlOrNull()
                ?: throw McpEndpointException(INVALID_ENDPOINT_MESSAGE)
        if (
            (parsed.scheme != "http" && parsed.scheme != "https") ||
            parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty()
        ) {
            throw McpEndpointException(INVALID_ENDPOINT_MESSAGE)
        }

        val rawPath = parsed.encodedPath.trimEnd('/')
        val normalizedPath =
            when {
                rawPath.isEmpty() -> MCP_PATH_PREFIX
                rawPath == MCP_PATH_PREFIX ||
                    rawPath.startsWith("$MCP_PATH_PREFIX/") -> rawPath
                else -> throw McpEndpointException(INVALID_ENDPOINT_MESSAGE)
            }
        if (normalizedPath.length > MAX_PATH_LENGTH) {
            throw McpEndpointException(INVALID_ENDPOINT_MESSAGE)
        }

        return parsed.newBuilder()
            .encodedPath(normalizedPath)
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }

    fun isValid(raw: String): Boolean =
        try {
            normalizeEndpoint(raw)
            true
        } catch (_: McpEndpointException) {
            false
        }

    private const val MAX_PATH_LENGTH = 256
}
