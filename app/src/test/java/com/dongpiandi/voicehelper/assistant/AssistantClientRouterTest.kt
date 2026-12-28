package com.dongpiandi.voicehelper.assistant

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantClientRouterTest {
    @Test
    fun currentRouteCallsOnlyCurrentApiClient() = runBlocking {
        val current = RecordingClient(ChatResult("当前接口回答", "current-model"))
        val pc = RecordingClient(ChatResult("电脑回答", "codex-model"))
        val router =
            AssistantClientRouter(
                routeProvider = { AssistantRoute.CURRENT_API },
                currentApi = current,
                pcCodex = pc,
            )
        val history = listOf(ConversationTurn("上一问", "上一答"))

        val result = router.complete(AssistantRoute.CURRENT_API, "当前问题", history)

        assertEquals(ChatResult("当前接口回答", "current-model"), result)
        assertEquals(1, current.calls.size)
        assertEquals(RecordedCall("当前问题", history), current.calls.single())
        assertTrue(pc.calls.isEmpty())
    }

    @Test
    fun pcRouteCallsOnlyPcCodexClient() = runBlocking {
        val current = RecordingClient(ChatResult("当前接口回答", "current-model"))
        val pc = RecordingClient(ChatResult("电脑回答", "codex-model"))
        val router =
            AssistantClientRouter(
                routeProvider = { AssistantRoute.PC_CODEX },
                currentApi = current,
                pcCodex = pc,
            )
        val history = listOf(ConversationTurn("上一问", "上一答"))

        val result = router.complete(AssistantRoute.PC_CODEX, "打开投影仪", history)

        assertEquals(ChatResult("电脑回答", "codex-model"), result)
        assertEquals(1, pc.calls.size)
        assertEquals(RecordedCall("打开投影仪", history), pc.calls.single())
        assertTrue(current.calls.isEmpty())
    }

    @Test
    fun completeUsesCapturedRouteSnapshotWithoutRereadingProvider() = runBlocking {
        var selectedRoute = AssistantRoute.CURRENT_API
        val current = RecordingClient(ChatResult("当前接口回答", "current-model"))
        val pc = RecordingClient(ChatResult("电脑回答", "codex-model"))
        val router =
            AssistantClientRouter(
                routeProvider = { selectedRoute },
                currentApi = current,
                pcCodex = pc,
            )

        val snapshot = router.currentRoute()
        selectedRoute = AssistantRoute.PC_CODEX

        val result = router.complete(snapshot, "保持原路径", emptyList())

        assertEquals(ChatResult("当前接口回答", "current-model"), result)
        assertEquals(1, current.calls.size)
        assertTrue(pc.calls.isEmpty())
        assertEquals(AssistantRoute.PC_CODEX, router.currentRoute())
    }

    @Test
    fun pcRouteFailureDoesNotFallBackToCurrentApi() = runBlocking {
        val current = RecordingClient(ChatResult("不应调用", "current-model"))
        val pc = RecordingClient(ChatResult("电脑 Codex 暂不可用。", ""))
        val router =
            AssistantClientRouter(
                routeProvider = { AssistantRoute.PC_CODEX },
                currentApi = current,
                pcCodex = pc,
            )

        val result = router.complete(AssistantRoute.PC_CODEX, "打开投影仪", emptyList())

        assertEquals(ChatResult("电脑 Codex 暂不可用。", ""), result)
        assertEquals(1, pc.calls.size)
        assertTrue(current.calls.isEmpty())
    }

    @Test
    fun pcRouteExceptionDoesNotFallBackToCurrentApi() {
        val current = RecordingClient(ChatResult("不应调用", "current-model"))
        val failure = IllegalStateException("pc offline")
        val pc = RecordingClient(failure = failure)
        val router =
            AssistantClientRouter(
                routeProvider = { AssistantRoute.PC_CODEX },
                currentApi = current,
                pcCodex = pc,
            )

        val thrown =
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    router.complete(AssistantRoute.PC_CODEX, "打开投影仪", emptyList())
                    Unit
                }
            }

        assertEquals(failure, thrown)
        assertEquals(1, pc.calls.size)
        assertTrue(current.calls.isEmpty())
    }

    @Test
    fun localCommandsAndAndroidActionsAreAllowedOnlyOnCurrentApiRoute() {
        val router =
            AssistantClientRouter(
                routeProvider = { AssistantRoute.CURRENT_API },
                currentApi = RecordingClient(),
                pcCodex = RecordingClient(),
            )

        assertTrue(router.allowsLocalExplicitCommands(AssistantRoute.CURRENT_API))
        assertTrue(router.allowsAndroidActions(AssistantRoute.CURRENT_API))
        assertFalse(router.allowsLocalExplicitCommands(AssistantRoute.PC_CODEX))
        assertFalse(router.allowsAndroidActions(AssistantRoute.PC_CODEX))
    }
}

private data class RecordedCall(
    val userPrompt: String,
    val history: List<ConversationTurn>,
)

private class RecordingClient(
    private val result: ChatResult = ChatResult("回答", "model"),
    private val failure: Throwable? = null,
) : AssistantClient {
    val calls = mutableListOf<RecordedCall>()

    override suspend fun complete(
        userPrompt: String,
        history: List<ConversationTurn>,
    ): ChatResult {
        calls += RecordedCall(userPrompt, history.toList())
        failure?.let { throw it }
        return result
    }
}
