package com.alex.android_telemetry.ui.settings

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.alex.android_telemetry.sensors.platform.GyroBridgeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import java.util.Locale

/** Shows real, bias-corrected gyro readings on Chipsee without synthetic data. */
@Composable
fun ChipseeBenchSensorPanel(
    allowBridgeRead: Boolean = true,
) {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    val accel = remember { manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) }
    val gyro = remember { manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) }
    var accelReading by remember { mutableStateOf("Ожидание показаний") }
    var gyroReading by remember { mutableStateOf("Ожидание показаний") }

    DisposableEffect(manager, accel, gyro) {
        var lastAccelUpdate = 0L
        var lastGyroUpdate = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val now = SystemClock.elapsedRealtime()
                when (event.sensor.type) {
                    Sensor.TYPE_ACCELEROMETER -> if (now - lastAccelUpdate >= 250L) {
                        lastAccelUpdate = now
                        accelReading = String.format(
                            Locale.US, "X %.3f  Y %.3f  Z %.3f м/с²",
                            event.values[0], event.values[1], event.values[2]
                        )
                    }
                    Sensor.TYPE_GYROSCOPE -> if (now - lastGyroUpdate >= 250L) {
                        lastGyroUpdate = now
                        gyroReading = String.format(
                            Locale.US, "X %.4f  Y %.4f  Z %.4f рад/с",
                            event.values[0], event.values[1], event.values[2]
                        )
                    }
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        accel?.let { manager.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
        gyro?.let { manager.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
        onDispose { manager.unregisterListener(listener) }
    }

    LaunchedEffect(gyro, allowBridgeRead) {
        if (gyro != null) return@LaunchedEffect
        if (!allowBridgeRead) {
            gyroReading = "измерения доступны в записи поездки"
            return@LaunchedEffect
        }
        // This panel is visible only when idle: it is the sole socket client.
        while (isActive) {
            try {
                withContext(Dispatchers.IO) {
                    var lastUiUpdate = 0L
                    GyroBridgeClient().readings().collect { raw ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUiUpdate >= 250L) {
                            lastUiUpdate = now
                            gyroReading = String.format(
                                Locale.US, "X %.4f  Y %.4f  Z %.4f рад/с (GyroBridge)",
                                raw.xRadPerSec, raw.yRadPerSec, raw.zRadPerSec
                            )
                        }
                    }
                }
                gyroReading = "ожидание GyroBridge"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                gyroReading = "GyroBridge ещё не подключён"
            }
            delay(1500L)
        }
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Живые данные датчиков (без имитации)")
        Text("Акселерометр: " + if (accel == null) "недоступен" else accelReading)
        Text("Гироскоп: " + gyroReading)
        Text("Данные гироскопа с компенсацией смещения нуля. Для поездки — Старт / Стоп.")
    }
}
