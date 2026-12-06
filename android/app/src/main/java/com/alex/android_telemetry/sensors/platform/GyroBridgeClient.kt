package com.alex.android_telemetry.sensors.platform

import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * GyroBridge is a privileged device-local service.
 * No TCP listener and no embedded shared secret: native daemon verifies SO_PEERCRED
 * against the installed app UID. Unix socket is not exposed to remote networks.
 */
internal class GyroBridgeClient(
    private val path: String = "/data/local/tmp/dt_gyrobridge_prod.sock",
) {
    data class Sample(
        val sequence: Long,
        val timestampMonotonicNs: Long,
        val xRadPerSec: Double,
        val yRadPerSec: Double,
        val zRadPerSec: Double,
    )

    fun readings(): Flow<Sample> = flow {
        LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = 2500
            val reader = BufferedReader(
                InputStreamReader(socket.inputStream, StandardCharsets.UTF_8)
            )
            var previousSequence: Long? = null
            while (true) {
                val line = reader.readLine() ?: break
                val fields = line.split(',')
                if (fields.size != 5) continue
                val seq = fields[0].toLongOrNull() ?: continue
                val timestamp = fields[1].toLongOrNull() ?: continue
                val x = fields[2].toDoubleOrNull() ?: continue
                val y = fields[3].toDoubleOrNull() ?: continue
                val z = fields[4].toDoubleOrNull() ?: continue
                if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
                val last = previousSequence
                if (last != null && seq != last + 1L) {
                    throw IllegalStateException(
                        "GyroBridge sequence discontinuity: previous=$last current=$seq"
                    )
                }
                previousSequence = seq
                emit(Sample(seq, timestamp, x, y, z))
            }
        }
    }.flowOn(Dispatchers.IO)
}
