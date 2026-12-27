package com.dongpiandi.voicehelper

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal object ForegroundVoiceCommand {
    const val FOLIA = "top.izuna.foliamajor"
    const val DOUYIN = "com.dongpiandi.douyintv"
    const val VIDEO_PRO = "com.dongpiandi.videopro"
    const val HONGGUO = "com.edwinpzy.hongguoduanju"
    const val QIUJI = "com.qiubo.optimaltv.public"

    private val politeness = Regex("^(?:请|麻烦你|麻烦|帮我|给我|替我|[，,：:\\s])+")
    private val ending = Regex("(?:吧|谢谢|[。！!，,\\s])+$")
    private val entryVerb = Regex("^(?:我想听|我要听|播放一下|播放|打开|放一下|放|听)")
    private val namedEntry = Regex("^(歌单|专辑|电台)[：:\\s]*(.{1,60})$")
    private val playlistSuffix = Regex("^(.{1,60})歌单$")
    private val search = Regex("^(?:搜索一下|搜一下|搜索|搜)[：:\\s]*(.{1,60})$")
    private val click = Regex("^(?:点击|点一下|点)[：:\\s]*[“「\"]?(.{1,30}?)[”」\"]?$")
    private val clickLabels = setOf("跳过广告", "跳过", "全屏", "退出全屏", "选集", "关闭")
    private val leagues = setOf("英超", "西甲", "意甲", "德甲", "法甲", "中超", "欧冠", "欧联")
    private val numeral = "[0-9零〇一二两三四五六七八九十百]+"
    private val episode = Regex("^(?:播放|跳到|切到)?第($numeral)集$")
    private val seek = Regex("^(快进|快退|跳到)(?:第)?($numeral)(秒|分钟|分)$")
    private val speed = Regex("^([0-9]+(?:[.点][0-9]+)?|一[.点]五|一|两|二)倍速$")
    private val playerOperations = mapOf(
        "打开选集" to "episodes",
        "下一集" to "next",
        "上一集" to "previous",
        "暂停" to "pause",
        "暂停播放" to "pause",
        "播放" to "play",
        "继续播放" to "play",
        "恢复播放" to "play",
        "从头播放" to "restart",
        "收藏这部剧" to "favorite_on",
        "取消收藏" to "favorite_off",
        "打开弹幕" to "danmaku_on",
        "开启弹幕" to "danmaku_on",
        "关闭弹幕" to "danmaku_off",
    )
    private val entries = mapOf(
        "每日推荐" to "daily_recommendations",
        "日推" to "daily_recommendations",
        "私人fm" to "personal_fm",
        "私人漫游" to "personal_fm",
        "我喜欢的歌" to "liked",
        "我喜欢的音乐" to "liked",
        "红心歌单" to "liked",
        "本地音乐" to "local",
        "本地歌曲" to "local",
        "最近听过的歌" to "recent",
        "最近播放" to "recent",
        "云盘音乐" to "cloud",
        "云盘歌曲" to "cloud",
    )

    fun resolve(input: String, packageName: String?): ExplicitCommand? {
        if (packageName == null || input.endsWith('？') || input.endsWith('?')) return null
        val phrase = ending.replace(politeness.replace(input, ""), "").trim()
        if (packageName == VIDEO_PRO || packageName == HONGGUO) {
            playerCommand(packageName, phrase)?.let { return it }
        }
        when (packageName) {
            QIUJI -> qiujiControl(phrase)?.let { return it }
            FOLIA -> {
                foliaControl(phrase)?.let { return it }
                if (phrase in setOf("继续听刚才的歌", "继续上次播放", "继续上次听的歌")) {
                    return ExplicitCommand.PlayMusicEntry("music.resume")
                }
                val query = entryVerb.replace(phrase, "").trim()
                if (query != phrase && query.isNotEmpty()) {
                    entries[query.lowercase().replace(" ", "")]?.let { entry ->
                        return ExplicitCommand.PlayMusicEntry("music.$entry")
                    }
                    namedEntry.matchEntire(query)?.destructured?.let { (kind, name) ->
                        val entry = when (kind) {
                            "歌单" -> "playlist"
                            "专辑" -> "album"
                            else -> "radio"
                        }
                        return ExplicitCommand.PlayMusicEntry("music.$entry", name.trim())
                    }
                    playlistSuffix.matchEntire(query)?.groupValues?.get(1)?.let { name ->
                        return ExplicitCommand.PlayMusicEntry("music.playlist", name.trim())
                    }
                    if (!phrase.startsWith("打开")) {
                        MusicPlayCommandParser.parse(phrase, allowImplicitMusic = true)?.let {
                            return ExplicitCommand.PlayMusic(it)
                        }
                    }
                }
            }
            DOUYIN -> DouyinVoiceCommandParser.parse(phrase, inForeground = true)?.let {
                return ExplicitCommand.ControlDouyin(it)
            }
            VIDEO_PRO -> search.matchEntire(phrase)?.groupValues?.get(1)?.let {
                return ExplicitCommand.OpenVideoSearch(VideoSearchRequest(it.trim(), false))
            }
        }
        click.matchEntire(phrase)?.groupValues?.get(1)?.trim()?.let { label ->
            if (label in clickLabels) return ExplicitCommand.ClickVisibleControl(label)
        }
        return null
    }

    private fun playerCommand(packageName: String, phrase: String): ExplicitCommand.ControlForeground? {
        fun command(operation: String, argument: Any? = null) =
            ExplicitCommand.ControlForeground(packageName, operation, argument?.toString())

        playerOperations[phrase]?.let { return command(it) }
        if (phrase in setOf("恢复原速", "正常倍速", "恢复正常速度")) return command("speed", 1f)
        if (phrase == "慢一点") return command("speed", 0.75f)
        episode.matchEntire(phrase)?.groupValues?.get(1)?.let { value ->
            return number(value)?.takeIf { it in 1..1000 }?.let { command("episode", it) }
        }
        seek.matchEntire(phrase)?.destructured?.let { (verb, value, unit) ->
            val amount = number(value)?.takeIf { it in 0..36000 } ?: return null
            val milliseconds = amount * if (unit == "秒") 1000L else 60000L
            return when (verb) {
                "快进" -> command("seek_relative", milliseconds)
                "快退" -> command("seek_relative", -milliseconds)
                else -> command("seek_absolute", milliseconds)
            }
        }
        speed.matchEntire(phrase)?.groupValues?.get(1)?.let { value ->
            val rate = when (value) {
                "一" -> 1f
                "两", "二" -> 2f
                "一点五", "一.五" -> 1.5f
                else -> value.replace('点', '.').toFloatOrNull()
            }
            return rate?.takeIf { it in 0.5f..3f }?.let { command("speed", it) }
        }
        if (packageName == VIDEO_PRO) {
            return when (phrase) {
                "跳过片头" -> command("skip_intro")
                "换个线路", "切换下一条源", "换个源" -> command("source_next")
                "刷新播放" -> command("reconnect")
                "切换画面比例" -> command("aspect_cycle")
                "铺满全屏", "铺满画面" -> command("aspect_fill")
                "原始比例" -> command("aspect_original")
                "切到电影" -> command("tab", "movie")
                "切到电视剧" -> command("tab", "series")
                "切到动漫" -> command("tab", "anime")
                "切到综艺" -> command("tab", "variety")
                "切到收藏", "打开我的收藏" -> command("tab", "favorite")
                else -> null
            }
        }
        return when (phrase) {
            "加入稍后再看" -> command("watch_later")
            "打开排行榜" -> command("rank")
            "看历史记录", "打开历史记录" -> command("history")
            else -> search.matchEntire(phrase)?.groupValues?.get(1)?.let { command("search", it.trim()) }
        }
    }

    private fun foliaControl(phrase: String): ExplicitCommand.ControlForeground? {
        val operation = when (phrase) {
            "上一首" -> "previous"
            "下一首" -> "next"
            "暂停", "暂停播放" -> "pause"
            "播放", "继续", "继续播放", "恢复播放" -> "play"
            "重播这首", "重播这首歌", "从头播放" -> "restart"
            "喜欢这首歌", "收藏这首歌" -> "favorite_on"
            "取消喜欢", "取消喜欢这首歌" -> "favorite_off"
            "打开播放列表", "显示播放队列" -> "queue_open"
            "关闭列表", "关闭播放列表", "关闭播放队列" -> "queue_close"
            "打开搜索" -> "search_open"
            "打开特效设置" -> "effects_open"
            "换个歌词样式", "换个歌词特效" -> "lyrics_next"
            "换个背景", "换个背景特效" -> "background_next"
            else -> null
        }
        if (operation != null) return ExplicitCommand.ControlForeground(FOLIA, operation)
        return playerCommand(FOLIA, phrase)?.takeIf {
            it.operation == "seek_relative" || it.operation == "seek_absolute"
        }
    }

    private fun qiujiControl(phrase: String): ExplicitCommand.ControlForeground? {
        val operation = when (phrase) {
            "换个信号源", "换一个信号源", "换下一条线路", "切换下一条线路" -> "source_next"
            "刷新重连", "刷新直播", "重新连接" -> "reconnect"
            "返回赛程列表", "返回赛程", "回到赛程" -> "return_schedule"
            "切换画面比例" -> "aspect_cycle"
            "铺满全屏", "铺满画面" -> "aspect_fill"
            "原始比例" -> "aspect_original"
            else -> null
        }
        if (operation != null) return ExplicitCommand.ControlForeground(QIUJI, operation)
        if (phrase in setOf("显示全部比赛", "显示所有比赛", "取消联赛筛选")) {
            return ExplicitCommand.ControlForeground(QIUJI, "filter_league", "all")
        }
        val league = phrase.removePrefix("只").removePrefix("看")
        if (league != phrase && league in leagues) {
            return ExplicitCommand.ControlForeground(QIUJI, "filter_league", league)
        }
        return null
    }

    private fun number(value: String): Int? {
        value.toIntOrNull()?.let { return it }
        if (value.length > 6) return null
        val digits = "零一二三四五六七八九"
        var total = 0
        var pending = 0
        for (character in value.replace('两', '二').replace('〇', '零')) {
            val digit = digits.indexOf(character)
            if (digit >= 0) {
                pending = pending * 10 + digit
            } else {
                val multiplier = when (character) {
                    '十' -> 10
                    '百' -> 100
                    else -> return null
                }
                total += maxOf(1, pending) * multiplier
                pending = 0
            }
        }
        return total + pending
    }

    fun dispatch(
        context: Context,
        command: ExplicitCommand.ControlForeground,
        onResult: (Boolean) -> Unit,
    ) {
        val intent = Intent("com.dongpiandi.voicehelper.action.FOREGROUND_CONTROL_V1")
            .setPackage(command.packageName)
            .putExtra("operation", command.operation)
            .putExtra("argument", command.argument)
        val result = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                onResult(resultCode == Activity.RESULT_OK)
            }
        }
        runCatching {
            context.sendOrderedBroadcast(intent, null, result, null, Activity.RESULT_CANCELED, null, null)
        }.onFailure { onResult(false) }
    }

    fun currentPackage(context: Context): String? =
        applicationRoot(context)?.packageName?.toString()

    fun click(context: Context, packageName: String, label: String): Boolean {
        val root = applicationRoot(context) ?: return false
        if (root.packageName?.toString() != packageName || packageName == context.packageName ||
            packageName == "com.android.settings" || packageName == "com.android.systemui"
        ) return false
        val matches = root.findAccessibilityNodeInfosByText(label)
            .filter { node ->
                node.isVisibleToUser && node.isEnabled && !node.isEditable &&
                    node.packageName?.toString() == packageName &&
                    (node.text?.toString() == label || node.contentDescription?.toString() == label)
            }
            .mapNotNull { clickTarget(it, packageName) }
            .distinct()
        return matches.singleOrNull()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun applicationRoot(context: Context): AccessibilityNodeInfo? {
        val service = context as? AccessibilityService ?: return null
        return runCatching {
            val windows = service.windows
            val active = windows.firstOrNull { it.isActive && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            if (active != null && active.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                return@runCatching null
            }
            val application = active ?: windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
            }
            application?.root
        }.getOrNull()
    }

    private fun clickTarget(node: AccessibilityNodeInfo, packageName: String): AccessibilityNodeInfo? {
        var candidate: AccessibilityNodeInfo? = node
        repeat(4) {
            val current = candidate ?: return null
            if (current.packageName?.toString() != packageName ||
                !current.isEnabled || !current.isVisibleToUser || current.isEditable
            ) return null
            if (current.isClickable) return current
            candidate = current.parent
        }
        return null
    }
}
