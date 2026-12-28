package com.dongpiandi.voicehelper

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.dongpiandi.voicehelper.assistant.AssistantConfig
import com.dongpiandi.voicehelper.assistant.AssistantConfigStore
import com.dongpiandi.voicehelper.assistant.AssistantRoute
import com.dongpiandi.voicehelper.assistant.CodexMcpConfig
import com.dongpiandi.voicehelper.assistant.CodexMcpConnectionTester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class VoiceHelperSetupActivity : Activity() {
    private val configStore by lazy { AssistantConfigStore(this) }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var routeGroup: RadioGroup
    private lateinit var currentRouteOption: RadioButton
    private lateinit var pcCodexRouteOption: RadioButton
    private lateinit var currentApiFields: LinearLayout
    private lateinit var pcCodexFields: LinearLayout
    private lateinit var baseUrlInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var codexMcpEndpointInput: EditText
    private lateinit var codexMcpTokenInput: EditText
    private lateinit var testConnectionButton: Button
    private lateinit var statusView: TextView
    private lateinit var conflictView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        setContentView(buildContent())
        loadConfig()
    }

    override fun onResume() {
        super.onResume()
        runCatching {
            ScheduledLiveFootballScheduler.rescheduleAll(this)
        }
        runCatching {
            ScheduledReminderScheduler.rescheduleAll(this)
        }
        refreshStatus()
    }

    override fun onDestroy() {
        ioScope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) refreshStatus()
    }

    private fun buildContent(): View {
        val root =
            FrameLayout(this).apply {
                background =
                    GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(
                            Color.rgb(7, 7, 11),
                            Color.rgb(16, 11, 24),
                            Color.rgb(7, 7, 11),
                        ),
                    )
            }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val column =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(72), dp(54), dp(72), dp(54))
            }
        scroll.addView(
            column,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(scroll)

        column.addView(
            text(
                value = "VOICE ROUTER",
                size = 15f,
                color = ACCENT,
                bold = true,
            ).apply {
                letterSpacing = 0.14f
            },
        )
        column.addView(
            text(
                value = "全局语音助手",
                size = 42f,
                color = Color.WHITE,
                bold = true,
            ).apply {
                setPadding(0, dp(8), 0, 0)
            },
        )
        column.addView(
            text(
                value =
                    "输入框内只做原厂语音听写；没有输入框时显示自有语音助手界面，" +
                        "识别继续使用原厂 AIUI，可由当前模型接口或电脑 Codex 执行，" +
                        "结果仍由原厂 TTS 播报。",
                size = 21f,
                color = Color.argb(185, 255, 255, 255),
            ).apply {
                setPadding(0, dp(10), 0, dp(28))
            },
        )

        statusView =
            text(
                value = "",
                size = 19f,
                color = Color.argb(220, 255, 255, 255),
            ).apply {
                setPadding(dp(26), dp(23), dp(26), dp(23))
                background = cardBackground()
                setLineSpacing(dp(5).toFloat(), 1f)
            }
        column.addView(
            statusView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        conflictView =
            text(
                value = "",
                size = 18f,
                color = Color.rgb(255, 179, 64),
            ).apply {
                setPadding(dp(4), dp(14), dp(4), 0)
            }
        column.addView(conflictView)

        column.addView(
            sectionTitle("助手执行路径").apply {
                setPadding(0, dp(28), 0, dp(12))
            },
        )
        routeGroup =
            RadioGroup(this).apply {
                orientation = RadioGroup.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        currentRouteOption =
            radioButton("当前模型接口").apply {
                id = View.generateViewId()
            }
        pcCodexRouteOption =
            radioButton("电脑 Codex").apply {
                id = View.generateViewId()
            }
        routeGroup.addView(
            currentRouteOption,
            RadioGroup.LayoutParams(
                RadioGroup.LayoutParams.WRAP_CONTENT,
                RadioGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                rightMargin = dp(28)
            },
        )
        routeGroup.addView(
            pcCodexRouteOption,
            RadioGroup.LayoutParams(
                RadioGroup.LayoutParams.WRAP_CONTENT,
                RadioGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        column.addView(routeGroup)
        column.addView(
            text(
                value =
                    "两条路径都固定使用 group/global-voice-helper，不提供模型选择。" +
                        "输入框听写始终只走原厂 AIUI，不受这里的选择影响。",
                size = 16f,
                color = Color.argb(135, 255, 255, 255),
            ).apply {
                setPadding(dp(4), dp(8), dp(4), dp(14))
            },
        )

        currentApiFields =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
        currentApiFields.addView(
            sectionTitle("当前模型接口").apply {
                setPadding(0, dp(8), 0, dp(12))
            },
        )
        baseUrlInput =
            input(
                hint = "OpenAI-compatible Base URL，例如 http://your-server:port/v1",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                action = EditorInfo.IME_ACTION_NEXT,
            )
        currentApiFields.addView(baseUrlInput, fieldParams())
        apiKeyInput =
            input(
                hint = "API Key（加密保存在本机）",
                inputType =
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD,
                action = EditorInfo.IME_ACTION_DONE,
            )
        currentApiFields.addView(apiKeyInput, fieldParams())
        currentApiFields.addView(
            text(
                value =
                    "保持现有 Responses API 行为，最多两次 web_search。" +
                        "明确命令和设备动作仍由电视本地执行；接口不可用时不会切到电脑 Codex。",
                size = 16f,
                color = Color.argb(135, 255, 255, 255),
            ).apply {
                setPadding(dp(4), dp(2), dp(4), dp(16))
            },
        )
        column.addView(currentApiFields)

        pcCodexFields =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
        pcCodexFields.addView(
            sectionTitle("电脑 Codex（Magpie）").apply {
                setPadding(0, dp(8), 0, dp(12))
            },
        )
        codexMcpEndpointInput =
            input(
                hint = "电脑地址，例如 http://电脑局域网IP:3425",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                action = EditorInfo.IME_ACTION_NEXT,
            )
        pcCodexFields.addView(codexMcpEndpointInput, fieldParams())
        codexMcpTokenInput =
            input(
                hint = "Magpie MCP 专用访问令牌（加密保存在本机）",
                inputType =
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD,
                action = EditorInfo.IME_ACTION_DONE,
            )
        pcCodexFields.addView(codexMcpTokenInput, fieldParams())
        pcCodexFields.addView(
            text(
                value =
                    "无输入框的助手请求全部交给电脑上的 Magpie 插件，由后台 Codex 执行；" +
                        "Codex 自己用 ADB 操作电脑端指定的投影仪。电脑离线或失败时直接报错，" +
                        "不会切回当前模型接口，也不会在电视上重复执行动作。",
                size = 16f,
                color = Color.argb(135, 255, 255, 255),
            ).apply {
                setPadding(dp(4), dp(2), dp(4), dp(16))
            },
        )
        column.addView(pcCodexFields)
        currentRouteOption.isChecked = true
        routeGroup.setOnCheckedChangeListener { _, _ -> updateRouteVisibility() }

        val actionRow1 =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START
            }
        actionRow1.addView(
            action("保存并切换", primary = true) { saveConfiguration() },
            actionParams(),
        )
        testConnectionButton =
            action("测试电脑连接") { testCodexConnection() }.apply {
                visibility = View.GONE
            }
        actionRow1.addView(testConnectionButton, actionParams())
        actionRow1.addView(
            action("允许麦克风") { requestMicrophone() },
            actionParams(),
        )
        column.addView(actionRow1)

        val actionRow2 =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START
                setPadding(0, dp(14), 0, 0)
            }
        actionRow2.addView(
            action("开启语音助手") { enableAccessibility() },
            actionParams(),
        )
        actionRow2.addView(
            action("无障碍设置") {
                VoiceHelperAccess.openSettings(this)
            },
            actionParams(),
        )
        actionRow2.addView(
            action("精确定时") { requestExactAlarmAccess() },
            actionParams(),
        )
        actionRow2.addView(
            action("返回") { finish() },
            actionParams(),
        )
        column.addView(actionRow2)

        column.addView(
            text(
                value =
                    "设备要求：坚果 S621 / Android 13，安装包必须以 32 位 armeabi-v7a 运行。" +
                        "原厂语音包只作为识别和 TTS 引擎保留，原厂助手窗口不会显示。",
                size = 15f,
                color = Color.argb(110, 255, 255, 255),
            ).apply {
                setPadding(dp(4), dp(28), dp(4), dp(8))
            },
        )
        return root
    }

    private fun loadConfig() {
        val route: AssistantRoute
        val config: AssistantConfig
        val codexConfig: CodexMcpConfig
        try {
            route = configStore.getRoute()
            config = configStore.get()
            codexConfig = configStore.getCodexMcpConfig()
        } catch (_: Exception) {
            Toast.makeText(this, "安全配置存储不可用", Toast.LENGTH_SHORT).show()
            return
        }
        baseUrlInput.setText(config.baseUrl)
        apiKeyInput.setText(config.apiKey)
        codexMcpEndpointInput.setText(codexConfig.endpoint)
        codexMcpTokenInput.setText(codexConfig.accessToken)
        routeGroup.check(
            when (route) {
                AssistantRoute.CURRENT_API -> currentRouteOption.id
                AssistantRoute.PC_CODEX -> pcCodexRouteOption.id
            },
        )
        updateRouteVisibility()
    }

    private fun selectedRoute(): AssistantRoute =
        if (pcCodexRouteOption.isChecked) {
            AssistantRoute.PC_CODEX
        } else {
            AssistantRoute.CURRENT_API
        }

    private fun updateRouteVisibility() {
        if (!::currentApiFields.isInitialized || !::pcCodexFields.isInitialized) return
        val usePcCodex = selectedRoute() == AssistantRoute.PC_CODEX
        currentApiFields.visibility = if (usePcCodex) View.GONE else View.VISIBLE
        pcCodexFields.visibility = if (usePcCodex) View.VISIBLE else View.GONE
        if (::testConnectionButton.isInitialized) {
            testConnectionButton.visibility = if (usePcCodex) View.VISIBLE else View.GONE
        }
    }

    private fun saveConfiguration() {
        val route = selectedRoute()
        try {
            when (route) {
                AssistantRoute.CURRENT_API -> {
                    configStore.save(
                        baseUrlInput.text?.toString().orEmpty(),
                        apiKeyInput.text?.toString().orEmpty(),
                    )
                    configStore.saveRoute(route)
                }
                AssistantRoute.PC_CODEX -> {
                    configStore.saveCodexMcpConfig(
                        codexMcpEndpointInput.text?.toString().orEmpty(),
                        codexMcpTokenInput.text?.toString().orEmpty(),
                    )
                    configStore.saveRoute(route)
                }
            }
            val message =
                when (route) {
                    AssistantRoute.CURRENT_API -> "已保存，当前使用模型接口"
                    AssistantRoute.PC_CODEX -> "已保存，当前使用电脑 Codex"
                }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            refreshStatus()
        } catch (error: Exception) {
            Toast.makeText(this, error.message ?: "配置保存失败", Toast.LENGTH_LONG).show()
        }
    }

    private fun testCodexConnection() {
        val endpoint = codexMcpEndpointInput.text?.toString().orEmpty()
        val accessToken = codexMcpTokenInput.text?.toString().orEmpty()
        testConnectionButton.isEnabled = false
        testConnectionButton.text = "正在测试…"
        ioScope.launch {
            val result =
                CodexMcpConnectionTester(
                    configProvider = { CodexMcpConfig(endpoint, accessToken) },
                ).test()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                testConnectionButton.isEnabled = true
                testConnectionButton.text = "测试电脑连接"
                Toast.makeText(
                    this@VoiceHelperSetupActivity,
                    result.message,
                    if (result.ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun requestMicrophone() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "麦克风权限已允许", Toast.LENGTH_SHORT).show()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
    }

    private fun enableAccessibility() {
        when (VoiceHelperAccess.requestEnable(this)) {
            VoiceHelperAccess.EnableRequest.ALREADY_ENABLED ->
                Toast.makeText(this, "全局语音助手已开启", Toast.LENGTH_SHORT).show()
            VoiceHelperAccess.EnableRequest.CONFLICT_REMAINS ->
                Toast.makeText(
                    this,
                    "无法关闭 Video Pro 的旧听写服务，请先在无障碍设置中关闭它",
                    Toast.LENGTH_LONG,
                ).show()
            VoiceHelperAccess.EnableRequest.VENDOR_REQUESTED ->
                Toast.makeText(this, "已请求系统开启，请稍候检查状态", Toast.LENGTH_SHORT).show()
            VoiceHelperAccess.EnableRequest.SETTINGS_OPENED -> Unit
            VoiceHelperAccess.EnableRequest.UNAVAILABLE ->
                Toast.makeText(this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestExactAlarmAccess() {
        if (ScheduledLiveFootballScheduler.canScheduleExactAlarms(this)) {
            Toast.makeText(this, "精确定时权限已允许", Toast.LENGTH_SHORT).show()
            return
        }
        if (ScheduledLiveFootballScheduler.openExactAlarmSettings(this)) {
            Toast.makeText(this, "请在系统设置中允许精确定时", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "无法打开精确定时设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val microphoneGranted =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        val serviceEnabled = VoiceHelperAccess.isEnabled(this)
        val vendorReady = VoiceHelperAccess.canUseVendorEngine(this)
        val route =
            try {
                configStore.getRoute()
            } catch (_: Exception) {
                null
            }
        val configured =
            try {
                route?.let(configStore::isConfigured) ?: false
            } catch (_: Exception) {
                false
            }
        val routeLabel =
            when (route) {
                AssistantRoute.CURRENT_API -> "当前模型接口"
                AssistantRoute.PC_CODEX -> "电脑 Codex"
                null -> "不可用"
            }
        val exactAlarmReady = ScheduledLiveFootballScheduler.canScheduleExactAlarms(this)
        statusView.text =
            buildString {
                append(statusLine("执行路径（$routeLabel）", route != null))
                append('\n')
                append(statusLine("麦克风", microphoneGranted))
                append('\n')
                append(statusLine("无障碍服务", serviceEnabled))
                append('\n')
                append(statusLine("原厂识别与 TTS", vendorReady))
                append('\n')
                append(statusLine("当前路径配置", configured))
                append('\n')
                append(statusLine("精确定时", exactAlarmReady))
            }
        conflictView.text =
            when {
                VoiceHelperAccess.conflictingDictationEnabled(this) ->
                    "检测到 Video Pro 的听写服务也处于开启状态。两个服务不要同时启用，否则会重复消费语音键。"
                else -> ""
            }
    }

    private fun statusLine(
        label: String,
        ready: Boolean,
    ): String = "${if (ready) "●" else "○"}  $label  ${if (ready) "就绪" else "未就绪"}"

    private fun input(
        hint: String,
        inputType: Int,
        action: Int,
    ): EditText =
        EditText(this).apply {
            this.hint = hint
            this.inputType = inputType
            imeOptions = action
            setSingleLine(true)
            textSize = 20f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(105, 255, 255, 255))
            setPadding(dp(22), dp(15), dp(22), dp(15))
            background =
                GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.argb(24, 255, 255, 255))
                    setStroke(dp(1), Color.argb(60, 255, 255, 255))
                }
        }

    private fun radioButton(label: String): RadioButton =
        RadioButton(this).apply {
            text = label
            textSize = 20f
            setTextColor(
                ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf(),
                    ),
                    intArrayOf(
                        Color.WHITE,
                        Color.argb(205, 255, 255, 255),
                    ),
                ),
            )
            buttonTintList =
                ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf(),
                    ),
                    intArrayOf(
                        ACCENT,
                        Color.argb(150, 255, 255, 255),
                    ),
                )
            setPadding(dp(10), dp(8), dp(18), dp(8))
            isFocusable = true
            isFocusableInTouchMode = true
        }

    private fun action(
        label: String,
        primary: Boolean = false,
        onClick: () -> Unit,
    ): Button =
        Button(this).apply {
            text = label
            textSize = 18f
            isAllCaps = false
            setTextColor(
                ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_focused),
                        intArrayOf(),
                    ),
                    intArrayOf(
                        Color.rgb(12, 10, 16),
                        if (primary) Color.WHITE else Color.argb(235, 255, 255, 255),
                    ),
                ),
            )
            background = buttonBackground(primary)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            setOnClickListener { onClick() }
            isFocusable = true
            isFocusableInTouchMode = true
        }

    private fun text(
        value: String,
        size: Float,
        color: Int,
        bold: Boolean = false,
    ): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    private fun sectionTitle(value: String): TextView =
        text(value, 22f, Color.rgb(220, 105, 255), bold = true)

    private fun fieldParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }

    private fun actionParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            rightMargin = dp(12)
            topMargin = dp(6)
            bottomMargin = dp(6)
        }

    private fun cardBackground(): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.argb(28, 255, 255, 255))
            setStroke(dp(1), Color.argb(50, 213, 107, 255))
        }

    private fun buttonBackground(primary: Boolean): StateListDrawable =
        StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                GradientDrawable().apply {
                    cornerRadius = dp(13).toFloat()
                    setColor(Color.WHITE)
                },
            )
            addState(
                intArrayOf(),
                GradientDrawable().apply {
                    cornerRadius = dp(13).toFloat()
                    setColor(if (primary) ACCENT else Color.argb(28, 255, 255, 255))
                    if (!primary) setStroke(dp(1), Color.argb(65, 255, 255, 255))
                },
            )
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REQUEST_MIC = 609
        val ACCENT: Int = Color.rgb(196, 79, 255)
    }
}
