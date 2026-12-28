package com.dongpiandi.voicehelper

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.dongpiandi.voice.core.SystemDictationRecognizer
import com.dongpiandi.voice.core.SystemDictationRecognizerFactory
import com.dongpiandi.voice.core.VendorAssistantSuppressor
import com.dongpiandi.voicehelper.assistant.AssistantAction
import com.dongpiandi.voicehelper.assistant.AssistantClientRouter
import com.dongpiandi.voicehelper.assistant.AssistantConfigStore
import com.dongpiandi.voicehelper.assistant.AssistantConfigurationException
import com.dongpiandi.voicehelper.assistant.ChatResult
import com.dongpiandi.voicehelper.assistant.ConversationHistory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * A complete helper-owned push-to-talk assistant turn. Recognition still comes from the installed
 * JMGO AIUI engine and spoken answers still use the factory TTS service, but the factory assistant
 * activity, dialog, NLP response, and overlay are never used.
 */
internal class VoiceAssistantController(
    private val context: Context,
    private val overlay: VoiceAssistantOverlay,
    private val beginMicrophoneForeground: () -> Boolean,
    private val endMicrophoneForeground: () -> Unit,
    private val recognizerFactory: () -> SystemDictationRecognizer = {
        SystemDictationRecognizerFactory.create(context)
    },
    private val chatClient: AssistantClientRouter =
        AssistantClientRouter(AssistantConfigStore(context)),
    private val tts: VendorTtsClient = VendorTtsClient(context),
    private val factorySuppressor: VendorAssistantSuppressor =
        VendorAssistantSuppressor(context),
) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session = AssistantTurnSession()
    private val history = ConversationHistory()
    private var recognizer: SystemDictationRecognizer? = null
    private var answerJob: Job? = null
    private var displayDismiss: Runnable? = null
    private var ownsVoiceKey = false
    private var consumesBackSequence = false
    private var lastFactorySuppressionAt = 0L
    private var liveFootballContext: LiveFootballContext? = null
    private var foregroundAtVoiceStart: String? = null

    private val listeningTimeout =
        Runnable {
            if (session.state == AssistantTurnSession.State.LISTENING) {
                fail(context.getString(R.string.assistant_timeout))
            }
        }
    private val resultTimeout =
        Runnable {
            if (session.state != AssistantTurnSession.State.WAITING_RESULT) return@Runnable
            val token = session.generation
            val transcript = session.finishTimedOut(token)
            if (transcript == null) {
                fail(context.getString(R.string.assistant_no_speech))
            } else {
                cleanupRecognizer()
                runCatching(endMicrophoneForeground)
                overlay.showThinking(transcript)
                answer(transcript, token)
            }
        }

    val active: Boolean
        get() =
            session.active ||
                answerJob?.isActive == true ||
                ownsVoiceKey

    fun onVoiceKeyEvent(event: KeyEvent): Boolean {
        if (!isVoiceKey(event)) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount != 0 || ownsVoiceKey) return true
                ownsVoiceKey = true
                startListening()
            }
            KeyEvent.ACTION_UP -> {
                if (!ownsVoiceKey) return false
                ownsVoiceKey = false
                if (event.isCanceled) {
                    cancel()
                } else {
                    releaseVoiceKey()
                }
            }
            else -> return false
        }
        return true
    }

    fun onNavigationKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BACK) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (!active && !overlay.isShowing) return false
                cancel()
                consumesBackSequence = true
                return true
            }
            KeyEvent.ACTION_UP -> {
                if (!consumesBackSequence) return false
                consumesBackSequence = false
                return true
            }
        }
        return false
    }

    fun onEditorChanged() {
        if (!active) {
            overlay.dismiss()
            history.clear()
        }
    }

    fun submitTextForTest(
        text: String,
        preserveHistory: Boolean = false,
    ) {
        cancelTurn(clearHistory = !preserveHistory)
        foregroundAtVoiceStart = ForegroundVoiceCommand.currentPackage(context)
        val token = session.injectForTest(text) ?: return
        overlay.showThinking(text)
        answer(text, token)
    }

    fun showThinkingForTest(question: String) {
        cancel()
        overlay.showThinking(question.trim())
    }

    fun showDemoForTest(
        question: String,
        answer: String,
    ) {
        cancel()
        overlay.showListening()
        main.postDelayed({ overlay.updateTranscript(question) }, DEMO_QUESTION_DELAY_MS)
        main.postDelayed({ overlay.showThinking(question) }, DEMO_THINKING_DELAY_MS)
        main.postDelayed(
            {
                overlay.showAnswer(
                    question,
                    answer,
                    DEMO_MODEL_LABEL,
                    false,
                )
            },
            DEMO_ANSWER_DELAY_MS,
        )
        main.postDelayed({ overlay.dismiss() }, DEMO_EXIT_DELAY_MS)
    }

    fun suppressUnexpectedFactorySession() {
        when (session.state) {
            AssistantTurnSession.State.LISTENING,
            AssistantTurnSession.State.WAITING_RESULT,
            -> factorySuppressor.begin()
            AssistantTurnSession.State.IDLE ->
                tts.stopFactoryReplyAndDismiss()
            AssistantTurnSession.State.RESPONDING -> Unit
        }
    }

    fun onFactoryWindowSeen() {
        val now = SystemClock.uptimeMillis()
        if (now - lastFactorySuppressionAt < FACTORY_SUPPRESSION_DEBOUNCE_MS) return
        lastFactorySuppressionAt = now
        when (session.state) {
            AssistantTurnSession.State.LISTENING,
            AssistantTurnSession.State.WAITING_RESULT,
            -> factorySuppressor.begin()
            AssistantTurnSession.State.RESPONDING ->
                tts.dismissFactoryUiOnly()
            AssistantTurnSession.State.IDLE ->
                tts.stopFactoryReplyAndDismiss()
        }
    }

    fun cancel() {
        cancelTurn(clearHistory = true)
    }

    private fun cancelTurn(clearHistory: Boolean) {
        main.removeCallbacks(listeningTimeout)
        main.removeCallbacks(resultTimeout)
        clearDisplayDismiss()
        answerJob?.cancel()
        answerJob = null
        session.cancel()
        if (clearHistory) history.clear()
        ownsVoiceKey = false
        consumesBackSequence = false
        cleanupRecognizer()
        runCatching(endMicrophoneForeground)
        factorySuppressor.finish()
        tts.cancel()
        overlay.dismiss()
    }

    fun close() {
        cancel()
        main.removeCallbacksAndMessages(null)
        factorySuppressor.close()
        overlay.close()
        scope.cancel()
    }

    private fun startListening() {
        foregroundAtVoiceStart = ForegroundVoiceCommand.currentPackage(context)
        main.removeCallbacks(listeningTimeout)
        main.removeCallbacks(resultTimeout)
        clearDisplayDismiss()
        answerJob?.cancel()
        answerJob = null
        cleanupRecognizer()
        session.cancel()
        tts.cancel()
        factorySuppressor.begin()
        overlay.showListening()

        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            fail(context.getString(R.string.dictation_permission_required))
            return
        }
        if (!runCatching(beginMicrophoneForeground).getOrDefault(false)) {
            fail(context.getString(R.string.assistant_microphone_unavailable))
            return
        }

        val token = session.begin()
        val engine = recognizerFactory()
        recognizer = engine
        try {
            engine.start(
                object : SystemDictationRecognizer.Listener {
                    override fun onPartial(text: String) {
                        main.post {
                            val current = session.observePartial(token, text) ?: return@post
                            if (session.state == AssistantTurnSession.State.LISTENING) {
                                overlay.updateTranscript(current)
                            } else {
                                overlay.showThinking(current)
                            }
                        }
                    }

                    override fun onResult(text: String) {
                        main.post {
                            val current = session.observeResult(token, text) ?: return@post
                            overlay.updateTranscript(current)
                            if (session.state == AssistantTurnSession.State.WAITING_RESULT) {
                                completeReleasedTurn(token)
                            }
                        }
                    }

                    override fun onError() {
                        main.post {
                            if (token == session.generation) {
                                fail(context.getString(R.string.assistant_no_speech))
                            }
                        }
                    }
                },
            )
            main.postDelayed(listeningTimeout, MAX_LISTENING_MS)
        } catch (error: Throwable) {
            Log.w(TAG, "recognizer start failed: ${error.javaClass.simpleName}")
            fail(context.getString(R.string.dictation_engine_unavailable))
        }
    }

    private fun releaseVoiceKey() {
        main.removeCallbacks(listeningTimeout)
        val token = session.generation
        if (!session.release(token)) {
            cleanupRecognizer()
            runCatching(endMicrophoneForeground)
            return
        }
        runCatching { recognizer?.stop() }
            .onFailure { error ->
                Log.w(TAG, "recognizer stop failed: ${error.javaClass.simpleName}")
                fail(context.getString(R.string.assistant_no_speech))
                return
            }
        factorySuppressor.finish()

        if (session.hasFinalResult) {
            completeReleasedTurn(token)
            return
        }
        overlay.showThinking(session.latestText)
        main.postDelayed(resultTimeout, MAX_RESULT_WAIT_MS)
    }

    private fun completeReleasedTurn(token: Int) {
        main.removeCallbacks(resultTimeout)
        main.removeCallbacks(listeningTimeout)
        val transcript = session.finishReleased(token) ?: return
        cleanupRecognizer()
        runCatching(endMicrophoneForeground)
        overlay.showThinking(transcript)
        answer(transcript, token)
    }

    private fun answer(
        transcript: String,
        token: Int,
    ) {
        if (transcript.isBlank()) {
            fail(context.getString(R.string.assistant_no_speech))
            return
        }
        val route =
            try {
                chatClient.currentRoute()
            } catch (_: AssistantConfigurationException) {
                showFailure(token, context.getString(R.string.assistant_unavailable))
                return
            }
        if (chatClient.allowsLocalExplicitCommands(route) && runExplicitCommand(transcript, token)) {
            return
        }
        answerJob?.cancel()
        answerJob =
            scope.launch {
                try {
                    val requestStartedAt = SystemClock.elapsedRealtime()
                    val result = chatClient.complete(route, transcript, history.snapshot())
                    if (!isCurrent(token)) return@launch
                    if (result.model.isBlank() || result.answer.isBlank()) {
                        showFailure(token, result.answer.ifBlank {
                            context.getString(R.string.assistant_unavailable)
                        })
                        return@launch
                    }
                    if (chatClient.allowsAndroidActions(route)) {
                        handleModelResult(token, transcript, result)
                    } else {
                        showModelAnswer(token, transcript, result)
                    }
                    Log.i(
                        TAG,
                        "assistant answered model=${result.model} " +
                            "webSearch=${result.usedWebSearch} chars=${result.answer.length} " +
                            "action=${result.action?.let { it::class.simpleName } ?: "none"} " +
                            "elapsedMs=${SystemClock.elapsedRealtime() - requestStartedAt}",
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!isCurrent(token)) return@launch
                    Log.w(TAG, "assistant request failed: ${error.javaClass.simpleName}")
                    showFailure(token, context.getString(R.string.assistant_unavailable))
                }
            }
    }

    private fun handleModelResult(
        token: Int,
        transcript: String,
        result: ChatResult,
    ) {
        when (val action = result.action) {
            null -> showModelAnswer(token, transcript, result)
            is AssistantAction.OpenLiveFootball ->
                launchLiveFootball(token, action.query)
            is AssistantAction.OpenVideoSearch ->
                launchVideo(
                    token,
                    VideoSearchRequest(
                        query = action.query,
                        openFirstResult = action.openFirstResult,
                    ),
                )
            is AssistantAction.OpenMusic ->
                launchMusic(token, action.query)
            is AssistantAction.ScheduleLiveFootball ->
                scheduleLiveFootball(token, transcript, action)
            is AssistantAction.ScheduleReminder ->
                scheduleReminder(token, transcript, action)
        }
    }

    private fun showModelAnswer(
        token: Int,
        transcript: String,
        result: ChatResult,
    ) {
        if (!isCurrent(token)) return
        history.add(transcript, result.answer)
        if (LiveFootballScheduleResolver.isFootballScheduleQuestion(transcript)) {
            liveFootballContext =
                LiveFootballContext(
                    answer = result.answer,
                    capturedAtEpochMs = System.currentTimeMillis(),
                )
        }
        factorySuppressor.stopPending()
        tts.cancel()
        overlay.showAnswer(
            transcript,
            result.answer,
            result.model,
            result.usedWebSearch,
        )
        tts.speak(result.answer)
        scheduleDismiss(result.answer.length)
    }

    private fun runExplicitCommand(
        transcript: String,
        token: Int,
    ): Boolean {
        val foreground = foregroundAtVoiceStart
        val command = ExplicitCommandResolver.resolve(transcript, foreground) ?: return false
        if (foreground != null && ForegroundVoiceCommand.currentPackage(context) != foreground &&
            command != ExplicitCommandResolver.resolve(transcript)
        ) {
            showFailure(token, context.getString(R.string.assistant_foreground_changed))
            return true
        }
        when (command) {
            is ExplicitCommand.ScheduleLiveFootball ->
                scheduleLiveFootballFallback(token, transcript, command.request)
            is ExplicitCommand.PlayMusic ->
                launchMusic(token, command.query)
            is ExplicitCommand.PlayMusicEntry ->
                finishForegroundControl(token, MusicPlayLauncher.openEntry(context, command.entry, command.query))
            is ExplicitCommand.ClickVisibleControl ->
                finishForegroundControl(
                    token,
                    foreground != null && ForegroundVoiceCommand.click(context, foreground, command.label),
                )
            is ExplicitCommand.ControlForeground ->
                ForegroundVoiceCommand.dispatch(context, command) { accepted ->
                    if (isCurrent(token)) finishForegroundControl(token, accepted)
                }
            is ExplicitCommand.OpenLiveFootball ->
                launchLiveFootball(token, command.request.query)
            is ExplicitCommand.OpenVideoSearch ->
                launchVideo(token, command.request)
            is ExplicitCommand.OpenApp ->
                launchInstalledApp(token, command.request.name)
            is ExplicitCommand.ControlDouyin ->
                launchDouyin(token, command.request)
            is ExplicitCommand.Control ->
                runGlobalControl(token, command.action)
        }
        Log.i(TAG, "explicit command handled type=${command::class.simpleName}")
        return true
    }

    private fun finishForegroundControl(token: Int, accepted: Boolean) {
        if (accepted) {
            finishExternalLaunch()
        } else {
            showFailure(token, context.getString(R.string.assistant_foreground_control_unavailable))
        }
    }

    private fun scheduleReminder(
        token: Int,
        transcript: String,
        action: AssistantAction.ScheduleReminder,
    ) {
        if (!isCurrent(token)) return
        val nowEpochMs = System.currentTimeMillis()
        if (action.followUp is AssistantAction.OpenLiveFootball &&
            !LiveFootballLauncher.isInstalled(context)
        ) {
            showFailure(
                token,
                context.getString(R.string.assistant_live_football_unavailable),
            )
            return
        }
        val booking =
            try {
                ScheduledReminderScheduler.schedule(
                    context = context,
                    triggerAtEpochMs = action.triggerAtEpochMs,
                    title = action.title,
                    message = action.message,
                    confirmLabel = action.confirmLabel,
                    followUp = action.followUp,
                    autoRunFollowUp = action.autoRunFollowUp,
                    nowEpochMs = nowEpochMs,
                )
            } catch (error: Exception) {
                Log.w(TAG, "reminder schedule failed type=${error.javaClass.simpleName}")
                showFailure(
                    token,
                    context.getString(
                        if (action.autoRunFollowUp) {
                            R.string.assistant_scheduled_action_failed
                        } else {
                            R.string.assistant_reminder_failed
                        },
                    ),
                )
                return
            }
        val scheduledTime =
            DateTimeFormatter
                .ofPattern("M月d日 HH:mm", Locale.CHINA)
                .withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(action.triggerAtEpochMs))
        val exact = booking.exactness == ScheduledReminderExactness.EXACT
        val template =
            when {
                action.autoRunFollowUp && exact ->
                    R.string.assistant_scheduled_action_confirmed
                action.autoRunFollowUp ->
                    R.string.assistant_scheduled_action_confirmed_inexact
                exact ->
                    R.string.assistant_reminder_confirmed
                else ->
                    R.string.assistant_reminder_confirmed_inexact
            }
        val answer = context.getString(template, scheduledTime, action.title)
        showLocalAnswer(
            token = token,
            transcript = transcript,
            answer = answer,
            modelLabel =
                context.getString(
                    if (action.autoRunFollowUp) {
                        R.string.assistant_scheduled_action_model_label
                    } else {
                        R.string.assistant_reminder_model_label
                    },
                ),
        )
        Log.i(
            TAG,
            "reminder schedule set exact=${booking.exactness.name} " +
                "auto=${action.autoRunFollowUp} hasFollowUp=${action.followUp != null}",
        )
    }

    private fun launchMusic(
        token: Int,
        query: String,
    ) {
        if (!isCurrent(token)) return
        if (MusicPlayLauncher.open(context, query)) {
            finishExternalLaunch()
            Log.i(TAG, "music-play launched chars=${query.length}")
        } else {
            showFailure(token, context.getString(R.string.assistant_music_app_unavailable))
        }
    }

    private fun launchVideo(
        token: Int,
        request: VideoSearchRequest,
    ) {
        if (!isCurrent(token)) return
        if (VideoSearchLauncher.open(context, request.query, request.openFirstResult)) {
            finishExternalLaunch()
            Log.i(
                TAG,
                "video-search launched chars=${request.query.length} " +
                    "openFirst=${request.openFirstResult}",
            )
        } else {
            showFailure(token, context.getString(R.string.assistant_video_pro_unavailable))
        }
    }

    private fun launchInstalledApp(
        token: Int,
        name: String,
    ) {
        if (!isCurrent(token)) return
        if (InstalledAppLauncher.open(context, name)) {
            finishExternalLaunch()
            Log.i(TAG, "installed app launched chars=${name.length}")
        } else {
            showFailure(
                token,
                context.getString(R.string.assistant_app_unavailable, name),
            )
        }
    }

    private fun launchDouyin(
        token: Int,
        request: DouyinVoiceRequest,
    ) {
        if (!isCurrent(token)) return
        if (DouyinVoiceLauncher.open(context, request)) {
            finishExternalLaunch()
            Log.i(
                TAG,
                "Douyin command launched operation=${request.operation.wireValue} " +
                    "chars=${request.query?.length ?: 0} openFirst=${request.openFirstResult}",
            )
        } else {
            showFailure(token, context.getString(R.string.assistant_douyin_unavailable))
        }
    }

    private fun runGlobalControl(
        token: Int,
        action: GlobalControlAction,
    ) {
        if (!isCurrent(token)) return
        if (GlobalControlExecutor.perform(context, action)) {
            finishExternalLaunch()
            Log.i(TAG, "global control handled action=${action.name}")
        } else {
            showFailure(
                token,
                context.getString(R.string.assistant_control_unavailable),
            )
        }
    }

    private fun launchLiveFootball(
        token: Int,
        query: String?,
    ) {
        if (!isCurrent(token)) return
        if (LiveFootballLauncher.open(context, query)) {
            finishExternalLaunch()
            Log.i(TAG, "football-live launched chars=${query?.length ?: 0}")
        } else {
            showFailure(token, context.getString(R.string.assistant_live_football_unavailable))
        }
    }

    private fun scheduleLiveFootball(
        token: Int,
        transcript: String,
        action: AssistantAction.ScheduleLiveFootball,
    ) {
        bookLiveFootball(
            token = token,
            transcript = transcript,
            query = action.query,
            displayName = action.displayName,
            kickoffAtEpochMs = action.kickoffAtEpochMs,
        )
    }

    private fun scheduleLiveFootballFallback(
        token: Int,
        transcript: String,
        request: LiveFootballScheduleRequest,
    ) {
        if (!isCurrent(token)) return
        val nowEpochMs = System.currentTimeMillis()
        val resolution =
            LiveFootballScheduleResolver.resolve(
                request = request,
                context = liveFootballContext,
                nowEpochMs = nowEpochMs,
                zone = ZoneId.systemDefault(),
            )
        when (resolution) {
            is LiveFootballScheduleResolution.Ready ->
                bookLiveFootball(
                    token = token,
                    transcript = transcript,
                    query = resolution.schedule.query,
                    displayName = resolution.schedule.displayName,
                    kickoffAtEpochMs = resolution.schedule.kickoffAtEpochMs,
                )
            LiveFootballScheduleResolution.NoContext ->
                showFailure(
                    token,
                    context.getString(R.string.assistant_live_schedule_no_context),
                )
            LiveFootballScheduleResolution.NoTime ->
                showFailure(
                    token,
                    context.getString(R.string.assistant_live_schedule_no_time),
                )
            LiveFootballScheduleResolution.NoMatch ->
                showFailure(
                    token,
                    context.getString(R.string.assistant_live_schedule_no_match),
                )
            LiveFootballScheduleResolution.Ambiguous ->
                showFailure(
                    token,
                    context.getString(R.string.assistant_live_schedule_ambiguous),
                )
            LiveFootballScheduleResolution.AlreadyStarted ->
                showFailure(
                    token,
                    context.getString(R.string.assistant_live_schedule_already_started),
                )
        }
    }

    private fun bookLiveFootball(
        token: Int,
        transcript: String,
        query: String,
        displayName: String,
        kickoffAtEpochMs: Long,
    ) {
        if (!isCurrent(token)) return
        if (!LiveFootballLauncher.isInstalled(context)) {
            showFailure(
                token,
                context.getString(R.string.assistant_live_football_unavailable),
            )
            return
        }
        val nowEpochMs = System.currentTimeMillis()
        val booking =
            try {
                ScheduledLiveFootballScheduler.schedule(
                    context = context,
                    query = query,
                    kickoffAtEpochMs = kickoffAtEpochMs,
                    nowEpochMs = nowEpochMs,
                )
            } catch (error: Exception) {
                Log.w(TAG, "football schedule failed type=${error.javaClass.simpleName}")
                showFailure(
                    token,
                    context.getString(R.string.assistant_live_schedule_failed),
                )
                return
            }
        val answer =
            if (kickoffAtEpochMs <= nowEpochMs + 1_000L) {
                val template =
                    if (booking.exactness == ScheduledLiveFootballExactness.EXACT) {
                        R.string.assistant_live_schedule_started_now
                    } else {
                        R.string.assistant_live_schedule_started_now_inexact
                    }
                context.getString(template, displayName)
            } else {
                val scheduledTime =
                    DateTimeFormatter
                        .ofPattern("M月d日 HH:mm", Locale.CHINA)
                        .withZone(ZoneId.systemDefault())
                        .format(Instant.ofEpochMilli(kickoffAtEpochMs))
                val template =
                    if (booking.exactness == ScheduledLiveFootballExactness.EXACT) {
                        R.string.assistant_live_schedule_confirmed
                    } else {
                        R.string.assistant_live_schedule_confirmed_inexact
                    }
                context.getString(template, scheduledTime, displayName)
            }
        showLocalAnswer(
            token = token,
            transcript = transcript,
            answer = answer,
            modelLabel = context.getString(R.string.assistant_schedule_model_label),
        )
        Log.i(
            TAG,
            "football schedule set exact=${booking.exactness.name} " +
                "chars=${displayName.length}",
        )
    }

    private fun showLocalAnswer(
        token: Int,
        transcript: String,
        answer: String,
        modelLabel: String,
    ) {
        if (!isCurrent(token)) return
        history.add(transcript, answer)
        factorySuppressor.stopPending()
        tts.cancel()
        overlay.showAnswer(
            transcript,
            answer,
            modelLabel,
            false,
        )
        tts.speak(answer)
        scheduleDismiss(answer.length)
    }

    private fun finishExternalLaunch() {
        main.removeCallbacks(listeningTimeout)
        main.removeCallbacks(resultTimeout)
        clearDisplayDismiss()
        session.cancel()
        history.clear()
        factorySuppressor.finish()
        tts.cancel()
        overlay.dismiss()
    }

    private fun showFailure(
        token: Int,
        message: String,
    ) {
        if (token != session.generation) return
        main.removeCallbacks(listeningTimeout)
        main.removeCallbacks(resultTimeout)
        session.cancel()
        history.clear()
        cleanupRecognizer()
        runCatching(endMicrophoneForeground)
        factorySuppressor.stopPending()
        tts.stopFactoryReplyAndDismiss()
        overlay.showError(message)
        tts.speak(message)
        scheduleDisplayDismiss(ERROR_DISPLAY_MS) { dismissDisplayedOverlay() }
    }

    private fun fail(message: String) {
        main.removeCallbacks(listeningTimeout)
        main.removeCallbacks(resultTimeout)
        session.cancel()
        history.clear()
        cleanupRecognizer()
        runCatching(endMicrophoneForeground)
        factorySuppressor.finish()
        factorySuppressor.stopPending()
        tts.stopFactoryReplyAndDismiss()
        overlay.showError(message)
        tts.speak(message)
        scheduleDisplayDismiss(ERROR_DISPLAY_MS) { dismissDisplayedOverlay() }
    }

    private fun scheduleDismiss(answerLength: Int) {
        val delay =
            (MIN_ANSWER_DISPLAY_MS + answerLength * ANSWER_DISPLAY_MS_PER_CHAR)
                .coerceIn(MIN_ANSWER_DISPLAY_MS, MAX_ANSWER_DISPLAY_MS)
        scheduleDisplayDismiss(delay) { finishDisplayedTurn() }
    }

    private fun finishDisplayedTurn() {
        if (session.state != AssistantTurnSession.State.RESPONDING) return
        session.cancel()
        tts.cancel()
        overlay.dismiss()
    }

    private fun dismissDisplayedOverlay() {
        session.cancel()
        history.clear()
        tts.cancel()
        overlay.dismiss()
    }

    private fun scheduleDisplayDismiss(
        delayMs: Long,
        action: () -> Unit,
    ) {
        clearDisplayDismiss()
        val runnable =
            Runnable {
                displayDismiss = null
                action()
            }
        displayDismiss = runnable
        main.postDelayed(runnable, delayMs)
    }

    private fun clearDisplayDismiss() {
        displayDismiss?.let(main::removeCallbacks)
        displayDismiss = null
    }

    private fun cleanupRecognizer() {
        main.removeCallbacks(listeningTimeout)
        main.removeCallbacks(resultTimeout)
        runCatching { recognizer?.cancel() }
        recognizer = null
    }

    private fun isCurrent(token: Int): Boolean =
        token == session.generation &&
            session.state == AssistantTurnSession.State.RESPONDING

    private fun isVoiceKey(event: KeyEvent): Boolean =
        event.keyCode == VENDOR_VOICE_KEY ||
            event.scanCode == VENDOR_VOICE_SCAN_CODE ||
            event.keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
            event.keyCode == KeyEvent.KEYCODE_ASSIST

    private companion object {
        const val TAG = "VoiceHelperAssistant"
        const val VENDOR_VOICE_KEY = 609
        const val VENDOR_VOICE_SCAN_CODE = 192
        const val MAX_LISTENING_MS = 30_000L
        const val MAX_RESULT_WAIT_MS = 8_000L
        const val FACTORY_SUPPRESSION_DEBOUNCE_MS = 500L
        const val ERROR_DISPLAY_MS = 8_000L
        const val MIN_ANSWER_DISPLAY_MS = 15_000L
        const val MAX_ANSWER_DISPLAY_MS = 120_000L
        const val ANSWER_DISPLAY_MS_PER_CHAR = 180L
        const val DEMO_QUESTION_DELAY_MS = 760L
        const val DEMO_THINKING_DELAY_MS = 1_500L
        const val DEMO_ANSWER_DELAY_MS = 4_500L
        const val DEMO_EXIT_DELAY_MS = 9_500L
        const val DEMO_MODEL_LABEL = "visual-qa"
    }
}
