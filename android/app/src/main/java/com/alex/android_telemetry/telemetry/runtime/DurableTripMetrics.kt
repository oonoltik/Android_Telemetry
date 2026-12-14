package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.ingest.api.TelemetryEventDto
import com.alex.android_telemetry.telemetry.trips.api.ClientAggDto
import com.alex.android_telemetry.telemetry.trips.api.ClientTripMetricsDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlin.math.abs

/** Finish from the immutable persisted batch envelopes, even after process death. */
internal class DurableTripMetrics(
    private val session: String,
    private val device: String,
    private val driver: String,
    private val expected: Int,
) {
    @Serializable
    private data class Envelope(
        @SerialName("session_id") val session: String,
        @SerialName("device_id") val device: String,
        @SerialName("driver_id") val driver: String? = null,
        @SerialName("batch_id") val batch: String,
        @SerialName("batch_seq") val seq: Int,
        val events: List<TelemetryEventDto> = emptyList(),
    )
    private data class Agg(var count: Int=0, var sum: Double=0.0, var max: Double=0.0) {
        fun add(v: Double) { count++; sum+=v; max=maxOf(max,v) }
        fun dto(km: Double) = ClientAggDto(count,sum,max,
            if(km>0) count/km else 0.0,if(km>0) sum/km else 0.0)
    }
    private val codec=Json { ignoreUnknownKeys=true }
    private val groups=mapOf("accel" to Agg(),"brake" to Agg(),"turn" to Agg(),"road" to Agg())
    private var next=1
    private var valid=true

    fun add(payload: String, batchId: String, seq: Int): Boolean {
        if(!valid) return false
        val b=try { codec.decodeFromString<Envelope>(payload) } catch (_: Exception) {
            valid=false;return false
        }
        if(b.session!=session || b.device!=device || b.driver!=driver ||
            b.batch!=batchId || b.seq!=seq || seq!=next || seq>expected) {
            valid=false;return false
        }
        for(e in b.events) {
            val key=when(e.type) {
                "accel","accel_in_turn" -> "accel"
                "brake","brake_in_turn" -> "brake"
                "turn" -> "turn"
                "road_anomaly" -> "road"
                else -> continue
            }
            if(e.origin!="client" || e.algoVersion!="v2" || !e.intensity.isFinite()) {
                valid=false;return false
            }
            groups.getValue(key).add(abs(e.intensity))
        }
        next++
        return true
    }

    fun finish(distanceM: Double): ClientTripMetricsDto? {
        if(!valid || expected<=0 || next!=expected+1 || !distanceM.isFinite() || distanceM<0) return null
        val km=distanceM/1000.0
        return ClientTripMetricsDto(distanceM,km,groups.getValue("brake").dto(km),
            groups.getValue("accel").dto(km),groups.getValue("road").dto(km),groups.getValue("turn").dto(km))
    }
}
