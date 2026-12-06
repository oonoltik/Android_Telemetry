package com.alex.android_telemetry

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.util.Log

/**
 * AOSP debug-only audio probe. No telemetry start/stop action is sent.
 * Can be invoked by adb with an explicit Activity intent.
 */
class VoicePlaybackTestActivity : Activity() {
    private var playback: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val output = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .joinToString { it.productName.toString() + " type=" + it.type }
        Log.i(TAG, "VOICE_TEST_BEGIN vol=" +
            am.getStreamVolume(AudioManager.STREAM_MUSIC) +
            " max=" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) +
            " output=" + output)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        playback = MediaPlayer.create(this, R.raw.trip_started, attributes, 0)
        val player = playback
        if (player == null) {
            Log.e(TAG, "VOICE_TEST_CREATE_FAILED")
            finish()
            return
        }
        player.setVolume(1.0f, 1.0f)
        player.setOnCompletionListener { Log.i(TAG, "VOICE_TEST_COMPLETED"); finish() }
        player.setOnErrorListener { _, what, extra ->
            Log.e(TAG, "VOICE_TEST_ERROR what=" + what + " extra=" + extra)
            finish()
            true
        }
        runCatching { player.start() }
            .onSuccess { Log.i(TAG, "VOICE_TEST_STARTED") }
            .onFailure { Log.e(TAG, "VOICE_TEST_START_FAILED", it); finish() }
    }

    override fun onDestroy() {
        runCatching { playback?.release() }
        playback = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "ChipseeVoiceTest"
    }
}
