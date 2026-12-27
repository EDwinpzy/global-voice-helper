package com.dongpiandi.voicehelper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ForegroundVoiceCommandTest {
    @Test
    fun dailyRecommendationsResolveToFoliaEntry() {
        val expected = ExplicitCommand.PlayMusicEntry("music.daily_recommendations")
        assertEquals(expected, ExplicitCommandResolver.resolve("帮我播放每日推荐。", ForegroundVoiceCommand.FOLIA))
        assertNotEquals(expected, ExplicitCommandResolver.resolve("帮我播放每日推荐。"))
    }

    @Test
    fun foregroundDouyinUsesItsOwnShortVideoControls() {
        assertEquals(
            ExplicitCommand.ControlDouyin(DouyinVoiceRequest(DouyinVoiceOperation.NEXT)),
            ExplicitCommandResolver.resolve("下一条", ForegroundVoiceCommand.DOUYIN),
        )
        assertEquals(
            ExplicitCommandResolver.resolve("打开红果短剧"),
            ExplicitCommandResolver.resolve("打开红果短剧", ForegroundVoiceCommand.DOUYIN),
        )
    }

    @Test
    fun searchesAndClicksAreScopedToCurrentApplication() {
        assertEquals(
            ExplicitCommand.OpenVideoSearch(VideoSearchRequest("狂飙", false)),
            ExplicitCommandResolver.resolve("搜一下狂飙", ForegroundVoiceCommand.VIDEO_PRO),
        )
        assertEquals(
            ExplicitCommand.ClickVisibleControl("选集"),
            ExplicitCommandResolver.resolve("点“选集”", "example.player"),
        )
    }

    @Test
    fun usesTheRightApplicationAndUnitsForPlaybackCommands() {
        assertEquals(
            ExplicitCommand.ControlForeground(ForegroundVoiceCommand.FOLIA, "next"),
            ExplicitCommandResolver.resolve("下一首", ForegroundVoiceCommand.FOLIA),
        )
        assertEquals(
            ExplicitCommand.ControlForeground(ForegroundVoiceCommand.HONGGUO, "episode", "12"),
            ExplicitCommandResolver.resolve("跳到第十二集", ForegroundVoiceCommand.HONGGUO),
        )
        assertEquals(
            ExplicitCommand.ControlForeground(ForegroundVoiceCommand.VIDEO_PRO, "seek_relative", "-30000"),
            ExplicitCommandResolver.resolve("快退三十秒", ForegroundVoiceCommand.VIDEO_PRO),
        )
        assertEquals(
            ExplicitCommand.ControlForeground(ForegroundVoiceCommand.QIUJI, "filter_league", "欧冠"),
            ExplicitCommandResolver.resolve("只看欧冠", ForegroundVoiceCommand.QIUJI),
        )
    }
}
