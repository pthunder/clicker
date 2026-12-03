package dev.clicker.remote

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.util.Log
import android.view.KeyEvent

/**
 * Receives Play/Pause and volume while the screen is off.
 *
 * A key pressed on a sleeping device wakes it, but Android withholds that press from the app's
 * window. Media and volume keys are the exception: they go to the active media session, so
 * Clicker keeps one. While the screen is on the activity consumes keys first and nothing arrives
 * here. Other keys (arrows, OK, power, mute) can't be recovered: their first press only wakes.
 */
class MediaKeys(context: Context, private val onPlayPause: () -> Unit, private val onVolume: (direction: Int) -> Unit) {
    private val session = MediaSession(context, "Clicker")

    init {
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(intent: Intent): Boolean {
                @Suppress("DEPRECATION")
                val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                if (event.keyCode !in PLAY_PAUSE_KEYS) return false
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    Log.w(TAG, "media key ${KeyEvent.keyCodeToString(event.keyCode)}")
                    onPlayPause()
                }
                return true
            }
        })
        // Volume belongs to another device, so Android reports steps instead of changing its own.
        session.setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
            override fun onAdjustVolume(direction: Int) {
                if (direction != 1 && direction != -1) return // 0 is the key's release
                Log.w(TAG, "media volume $direction")
                onVolume(direction)
            }
        })
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
        session.isActive = true
        runCatching { playSilence() }.onFailure { Log.w(TAG, "silence: $it") }
    }

    /** Android sends media keys to the app that last played audio, so play a moment of silence. */
    private fun playSilence() {
        val samples = ShortArray(RATE / 5)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build()
        track.write(samples, 0, samples.size)
        track.setNotificationMarkerPosition(samples.size)
        track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(t: AudioTrack) = t.release()
            override fun onPeriodicNotification(t: AudioTrack) {}
        })
        track.play()
    }

    fun release() = session.release()

    private companion object {
        const val TAG = "Clicker"
        const val RATE = 8000
        val PLAY_PAUSE_KEYS = setOf(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
        )
    }
}
