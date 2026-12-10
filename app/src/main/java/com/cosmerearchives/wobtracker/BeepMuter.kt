package com.cosmerearchives.wobtracker

import android.content.Context
import android.media.AudioManager

/**
 * Android's speech recognizer plays a chime every time listening starts or ends.
 * Review on the Go restarts listening often, so the chime would play constantly.
 * This mutes the streams the chime uses while the review runs, and always restores
 * them. The muted state is remembered in preferences, so a crash can be undone on
 * the next start.
 */
internal class BeepMuter(context: Context) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val prefs = context.getSharedPreferences("review_on_the_go", Context.MODE_PRIVATE)
    private val muted = mutableSetOf<Int>()

    init { restoreAfterCrash() }

    /** Notification and system sounds stay muted for the whole review. */
    fun muteForSession() {
        mute(AudioManager.STREAM_NOTIFICATION)
        mute(AudioManager.STREAM_SYSTEM)
    }

    /** Media is muted only while nothing is being read aloud. */
    fun muteMedia() = mute(AudioManager.STREAM_MUSIC)
    fun unmuteMedia() = unmute(AudioManager.STREAM_MUSIC)
    val mediaMuted: Boolean get() = AudioManager.STREAM_MUSIC in muted

    fun restoreAll() {
        muted.toList().forEach { unmute(it) }
        prefs.edit().remove(KEY).apply()
    }

    private fun mute(stream: Int) {
        if (stream in muted) return
        try {
            if (audio.isStreamMute(stream)) return // the user muted it; leave it alone
            audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
            muted.add(stream)
            save()
        } catch (_: Exception) {
            // Do Not Disturb can refuse changes to notification volume. A chime is better than a crash.
        }
    }

    private fun unmute(stream: Int) {
        if (stream !in muted) return
        try { audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
        muted.remove(stream)
        save()
    }

    private fun save() {
        prefs.edit().putString(KEY, muted.joinToString(",")).apply()
    }

    private fun restoreAfterCrash() {
        prefs.getString(KEY, null)?.split(',')?.mapNotNull { it.toIntOrNull() }?.forEach { stream ->
            try { audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
        }
        prefs.edit().remove(KEY).apply()
    }

    private companion object { const val KEY = "muted_streams" }
}
