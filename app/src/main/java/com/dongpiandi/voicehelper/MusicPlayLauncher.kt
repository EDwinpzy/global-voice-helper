package com.dongpiandi.voicehelper

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/** Starts the Music app's voice bridge with the requested song. */
internal object MusicPlayLauncher {
    private const val MUSIC_PACKAGE = "top.izuna.foliamajor"
    private const val ENTRY_ACTIVITY = "top.izuna.foliamajor.EntryActivity"
    private const val ACTION_VOICE_PLAY = "top.izuna.foliamajor.action.VOICE_PLAY"
    private const val ACTION_VOICE_COMMAND = "top.izuna.foliamajor.action.VOICE_COMMAND_V1"
    private const val EXTRA_QUERY = "query"
    private const val MAX_QUERY_LENGTH = 80
    private const val TAG = "VoiceHelperMusicPlay"

    fun open(
        context: Context,
        query: String,
    ): Boolean {
        val normalized = query.trim().take(MAX_QUERY_LENGTH)
        if (normalized.isEmpty()) return false

        return launch(context, Intent(ACTION_VOICE_PLAY).putExtra(EXTRA_QUERY, normalized))
    }

    fun openEntry(context: Context, entry: String, query: String?): Boolean =
        launch(
            context,
            Intent(ACTION_VOICE_COMMAND)
                .putExtra("operation", "PLAY_ENTRY")
                .putExtra("entry", entry)
                .putExtra(EXTRA_QUERY, query?.take(MAX_QUERY_LENGTH)),
        )

    private fun launch(context: Context, intent: Intent): Boolean {
        intent.setComponent(ComponentName(MUSIC_PACKAGE, ENTRY_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return try {
            context.startActivity(intent)
            true
        } catch (missing: ActivityNotFoundException) {
            Log.w(TAG, "Music voice activity unavailable")
            false
        } catch (denied: SecurityException) {
            Log.w(TAG, "Music voice activity denied")
            false
        }
    }
}
