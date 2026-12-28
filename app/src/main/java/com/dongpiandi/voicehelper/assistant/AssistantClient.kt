package com.dongpiandi.voicehelper.assistant

interface AssistantClient {
    suspend fun complete(
        userPrompt: String,
        history: List<ConversationTurn> = emptyList(),
    ): ChatResult
}

internal class AssistantClientRouter(
    private val routeProvider: () -> AssistantRoute,
    private val currentApi: AssistantClient,
    private val pcCodex: AssistantClient,
) {
    constructor(configStore: AssistantConfigStore) : this(
        routeProvider = configStore::getRoute,
        currentApi = OpenAiChatClient(configStore),
        pcCodex = CodexMcpClient(configStore),
    )

    fun currentRoute(): AssistantRoute = routeProvider()

    fun allowsLocalExplicitCommands(route: AssistantRoute): Boolean =
        route == AssistantRoute.CURRENT_API

    fun allowsAndroidActions(route: AssistantRoute): Boolean =
        route == AssistantRoute.CURRENT_API

    suspend fun complete(
        route: AssistantRoute,
        userPrompt: String,
        history: List<ConversationTurn>,
    ): ChatResult =
        when (route) {
            AssistantRoute.CURRENT_API -> currentApi.complete(userPrompt, history)
            AssistantRoute.PC_CODEX -> pcCodex.complete(userPrompt, history)
        }
}
