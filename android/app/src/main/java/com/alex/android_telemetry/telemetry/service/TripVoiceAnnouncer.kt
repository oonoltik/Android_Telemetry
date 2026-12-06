package com.alex.android_telemetry.telemetry.service

import android.content.Context
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.alex.android_telemetry.R
import com.alex.android_telemetry.telemetry.domain.model.TelemetryMode
import com.alex.android_telemetry.telemetry.domain.model.TripRuntimeState

/**
 * Offline Russian voice alerts for Chipsee. No speech engine, network request
 * or server modification is needed. Called on the service's Main dispatcher.
 */
internal class TripVoiceAnnouncer(context: Context) {
    private val appContext = context.applicationContext
    private val logic = VoiceAlertLogic()
    private val playbackQueue = ArrayDeque<VoiceAlert>()
    private var player: MediaPlayer? = null
    private var released = false

    fun tripStarted(sessionId: String?) {
        logic.tripStarted(sessionId, SystemClock.elapsedRealtime()).forEach(::enqueue)
    }

    fun poll(state: TripRuntimeState) {
        // Status announcements are intentionally disabled for long journeys.
        // Keep all detection logic and audio assets for later re-enabling.
        if (!STATUS_ALERTS_ENABLED) return
        val activeSessionId = state.sessionId?.takeIf {
            state.telemetryMode == TelemetryMode.COLLECTING
        }
        val nowMs = SystemClock.elapsedRealtime()
        val recentGps = state.lastLocationAt?.let {
            val age = System.currentTimeMillis() - it.toEpochMilliseconds()
            age in 0L..15_000L
        } ?: false
        val freshSpeed = state.currentSpeedMS?.takeIf { recentGps }

        // Inspect the cellular network, not just the default route (which may
        // currently be Ethernet or the iPhone hotspot).
        val cellularValidated = runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            cm.allNetworks.any { network ->
                cm.getNetworkCapabilities(network)?.let { capabilities ->
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                } == true
            }
        }.getOrElse { error ->
            Log.w(TAG, "cellular check failed; skip voice tick", error)
            return
        }

        logic.tick(
            currentSessionId = activeSessionId,
            nowMs = nowMs,
            cellularValidated = cellularValidated,
            gpsFixRecent = recentGps,
            freshSpeedMs = freshSpeed,
        ).forEach(::enqueue)
    }

    private fun enqueue(alert: VoiceAlert) {
        if (released) return
        // Safety gate: do not play a status alert even if it was queued elsewhere.
        if (!STATUS_ALERTS_ENABLED && alert != VoiceAlert.TRIP_STARTED) return
        if (playbackQueue.contains(alert)) return
        playbackQueue.addLast(alert)
        if (player == null) playNext()
    }

    private fun playNext() {
        if (released || player != null || playbackQueue.isEmpty()) return
        val alert = playbackQueue.removeFirst()
        val resId = when (alert) {
            VoiceAlert.TRIP_STARTED -> R.raw.trip_started
            VoiceAlert.LTE_LOST -> R.raw.lte_lost
            VoiceAlert.GPS_LOST -> R.raw.gps_lost
            VoiceAlert.MOVEMENT_RESUMED -> R.raw.moving_resumed
        }
        val next = runCatching {
            MediaPlayer.create(appContext, resId)
        }.onFailure { Log.e(TAG, "audio prepare error: $alert", it) }.getOrNull()
        if (next == null) {
            Log.w(TAG, "audio resource unavailable: $alert")
            playNext()
            return
        }
        player = next
        next.setOnCompletionListener { current ->
            current.release()
            if (player === current) player = null
            playNext()
        }
        next.setOnErrorListener { current, what, extra ->
            Log.e(TAG, "audio playback error: $alert what=$what extra=$extra")
            current.release()
            if (player === current) player = null
            playNext()
            true
        }
        runCatching { next.start() }
            .onSuccess { Log.i(TAG, "VOICE_ALERT $alert") }
            .onFailure {
                Log.e(TAG, "audio start failed: $alert", it)
                next.release()
                player = null
                playNext()
            }
    }

    fun release() {
        released = true
        playbackQueue.clear()
        runCatching { player?.release() }
        player = null
    }

    private companion object {
        const val TAG = "ChipseeVoice"
        // Only «Поездка началась» remains audible for now.
        // Set to true to restore LTE/GPS/resumed-movement notifications.
        const val STATUS_ALERTS_ENABLED = false
    }
}
