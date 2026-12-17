package com.alex.android_telemetry.telemetry.delivery

import android.content.Context
import android.util.Log
import com.alex.android_telemetry.BuildConfig
import com.alex.android_telemetry.telemetry.auth.TelemetryAuthApi
import com.alex.android_telemetry.telemetry.auth.TelemetryAuthManager
import com.alex.android_telemetry.telemetry.auth.TelemetryDeviceIdProvider
import com.alex.android_telemetry.telemetry.auth.TelemetryKeyIdStore
import com.alex.android_telemetry.telemetry.auth.TelemetryTokenStore
import com.alex.android_telemetry.telemetry.delivery.api.DeliveryRoute
import com.alex.android_telemetry.telemetry.delivery.api.OkHttpTelemetryDeliveryApi
import com.alex.android_telemetry.telemetry.delivery.storage.TelemetryDatabase
import com.alex.android_telemetry.telemetry.domain.TripFinishManager
import com.alex.android_telemetry.telemetry.domain.TripRepository
import com.alex.android_telemetry.telemetry.ingest.repository.TelemetryOutboxRepository
import com.alex.android_telemetry.telemetry.trips.api.OkHttpTripApi
import com.alex.android_telemetry.telemetry.trips.finish.FinishRetryScheduler
import com.alex.android_telemetry.telemetry.trips.storage.PendingTripFinishStore
import com.alex.android_telemetry.telemetry.trips.storage.TripDeliveryStatsStore
import com.alex.android_telemetry.telemetry.trips.storage.TripDeliveryDrainPriorityStore
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import com.alex.android_telemetry.telemetry.trips.api.FallbackTripApi
import com.alex.android_telemetry.telemetry.trips.api.TripApi
import com.alex.android_telemetry.telemetry.domain.PendingTelemetryBatchesReader

class TelemetryDeliveryGraph(
    val processor: TelemetryDeliveryProcessor,
    val tripRepository: TripRepository,
    val tripApi: TripApi,
    val reconcileRuReceipts: suspend () -> Boolean,
) {
    companion object {
        // Graphs are recreated by workers; retain the bounded route preference
        // across those graphs, not across a process restart.
        private val ingestRoutePreference = IngestRoutePreference()

        fun from(context: Context): TelemetryDeliveryGraph {
            val db = TelemetryDatabase.get(context)
            val dao = db.telemetryOutboxDao()

            val repository = TelemetryOutboxRepository(dao)

            val policy = TelemetryDeliveryPolicy()
            val retryDecider = TelemetryRetryDecider(policy)
            val backoff = TelemetryBackoffCalculator(policy)

            val okHttpClient = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()

            val json = Json {
                ignoreUnknownKeys = true
                encodeDefaults = false
            }

            val deviceIdProvider = TelemetryDeviceIdProvider(context)
            val tokenStore = TelemetryTokenStore(context)
            val keyIdStore = TelemetryKeyIdStore(context)

            val authApi = TelemetryAuthApi(
                euBaseUrl = TelemetryBackendConfig.EU_BASE_URL,
                ruBaseUrl = TelemetryBackendConfig.RU_BASE_URL,
                androidRegisterKey = BuildConfig.ANDROID_REGISTER_KEY,
                client = okHttpClient,
                json = json,
            )

            val authManager = TelemetryAuthManager(
                authApi = authApi,
                tokenStore = tokenStore,
                keyIdStore = keyIdStore,
                deviceIdProvider = deviceIdProvider,
            )

            val authTokenProvider: suspend () -> String? = {
                authManager.getValidToken()
            }

            val onUnauthorized: suspend () -> Unit = {
                authManager.invalidateToken()
            }

            val pendingTripFinishStore = PendingTripFinishStore(context, json)
            val tripDeliveryStatsStore = TripDeliveryStatsStore(context, json)
            val runtimeStateStore =
                com.alex.android_telemetry.telemetry.runtime.PersistentTripRuntimeStateStore(context)
            val finishRetryScheduler = FinishRetryScheduler(context)
            val deliveryDrainPriorityStore = TripDeliveryDrainPriorityStore(context, json)

            lateinit var tripRepository: TripRepository

            val deliveryFinishRetryHook = DeliveryFinishRetryHook(
                pendingStore = pendingTripFinishStore,
                statsStore = tripDeliveryStatsStore,
                retryScheduler = finishRetryScheduler,
                // Never wait for finish HTTP inside the ingest loop.
                finishImmediately = { null },
            )

            val euTripApi = OkHttpTripApi(
                baseUrl = TelemetryBackendConfig.EU_BASE_URL,
                authTokenProvider = { deviceId -> authManager.getValidToken() },
                onUnauthorized = { authManager.invalidateToken() },
                client = okHttpClient,
                json = json,
            )

            val ruTripApi = OkHttpTripApi(
                baseUrl = TelemetryBackendConfig.RU_BASE_URL,
                authTokenProvider = { deviceId -> authManager.getValidToken() },
                onUnauthorized = { authManager.invalidateToken() },
                client = okHttpClient,
                json = json,
            )

            val tripApi: TripApi = FallbackTripApi(
                primary = euTripApi,
                fallback = ruTripApi,
            )

            val tripFinishManager = TripFinishManager(
                tripApi = tripApi,
                pendingStore = pendingTripFinishStore,
                deliveryStatsStore = tripDeliveryStatsStore,
                finishRetryScheduler = finishRetryScheduler,
                pendingBatchesReader = object : PendingTelemetryBatchesReader {
                    override suspend fun countUndeliveredForSession(sessionId: String): Int {
                        return repository.countUnconfirmedRegularForSession(sessionId)
                    }
                    override suspend fun countConfirmedRegularForSession(sessionId: String): Int =
                        repository.countConfirmedRegularForSession(sessionId)
                },
                deliveryDrainPriorityStore = deliveryDrainPriorityStore,
            )

            tripRepository = TripRepository(
                tripApi = tripApi,
                tripFinishManager = tripFinishManager,
            )

            val euApi = OkHttpTelemetryDeliveryApi(
                baseUrl = TelemetryBackendConfig.EU_BASE_URL,
                route = DeliveryRoute.EU,
                authTokenProvider = authTokenProvider,
                onUnauthorized = onUnauthorized,
                client = okHttpClient,
                json = json,
            )

            val ruApi = OkHttpTelemetryDeliveryApi(
                baseUrl = TelemetryBackendConfig.RU_BASE_URL,
                route = DeliveryRoute.RU,
                authTokenProvider = authTokenProvider,
                onUnauthorized = onUnauthorized,
                client = okHttpClient,
                json = json,
            )

            val deliveryApi = FallbackTelemetryDeliveryApi(
                primary = euApi,
                fallback = ruApi,
                routePreference = ingestRoutePreference,
            )

            val processor = TelemetryDeliveryProcessor(
                repository = repository,
                api = deliveryApi,
                retryDecider = retryDecider,
                backoffCalculator = backoff,
                policy = policy,
                authManager = authManager,
                getPrioritySnapshot = {
                    val restored = runtimeStateStore.restore()

                    val activeSessionId =
                        if (restored?.sessionId != null &&
                            restored.telemetryMode == com.alex.android_telemetry.telemetry.domain.model.TelemetryMode.COLLECTING
                        ) {
                            restored.sessionId
                        } else {
                            null
                        }

                    val pendingFinishes = pendingTripFinishStore.getAll()
                    val pendingSessions = pendingFinishes.map { it.sessionId }
                    val newestManual = pendingFinishes.filter { it.trackingMode == "single_trip" }
                        .maxByOrNull { it.createdAt }?.sessionId

                    val blockingDrainSessions = mutableSetOf<String>()

                    for (item in deliveryDrainPriorityStore.getAll()) {
                        val localPending = repository.countUndeliveredForSession(item.sessionId)
                        val deliveredBatches = tripDeliveryStatsStore.getDeliveredBatches(item.sessionId)

                        if (localPending > 0) {
                            blockingDrainSessions += item.sessionId

                            Log.d(
                                "TelemetryDelivery",
                                "drain priority retained sessionId=${item.sessionId} localPending=$localPending delivered=$deliveredBatches",
                            )
                            continue
                        }

                        // This store is retained only after a validated finish.
                        // With no local outstanding batches there is no drain work.
                        deliveryDrainPriorityStore.remove(item.sessionId)
                    }

                    val result = buildSet {
                        activeSessionId?.let { add(it) }
                        newestManual?.let { add(it) }
                        if (activeSessionId == null && newestManual == null) {
                            addAll(pendingSessions)
                            addAll(blockingDrainSessions)
                        }
                    }

                    Log.d(
                        "TelemetryDelivery",
                        "prioritySessions resolved active=$activeSessionId pending=$pendingSessions drain=$blockingDrainSessions result=$result",
                    )

                    DeliveryPrioritySnapshot(
                        prioritySessionIds = result,
                        blockingPrioritySessionIds = blockingDrainSessions,
                    )
                },
                onBatchDelivered = { sessionId, route ->
                    deliveryFinishRetryHook.onBatchDelivered(
                        sessionId = sessionId,
                        route = route,
                    )
                    val pending = pendingTripFinishStore.getBySessionId(sessionId)
                    val expected = pending?.expectedBatchesCount
                    if (expected != null && expected > 0 &&
                        repository.countUnconfirmedRegularForSession(sessionId) == 0 &&
                        repository.countConfirmedRegularForSession(sessionId) >= expected) {
                        finishRetryScheduler.scheduleImmediate()
                    }
                },
            )

            return TelemetryDeliveryGraph(
                processor = processor,
                tripRepository = tripRepository,
                tripApi = tripApi,
                reconcileRuReceipts = {
                    val now = System.currentTimeMillis()
                    // EU retains raw batches for seven days. Absence of older raw
                    // rows can mean retention, not failed delivery; never replay
                    // an archived trip based on absence alone.
                    val pending = pendingTripFinishStore.getAll().filter {
                        val ended = runCatching { kotlinx.datetime.Instant.parse(it.clientEndedAt).toEpochMilliseconds() }.getOrNull()
                        ended != null && now - ended in 0..(6L * 24 * 60 * 60 * 1000)
                    }.sortedByDescending { it.createdAt }.map { it.sessionId }.distinct()
                    val rows = if (pending.isEmpty()) emptyList() else
                        dao.ruAcceptedForReconciliation(pending.take(500), now - 15_000L, 50)
                    var requeued = false
                    if (rows.isNotEmpty()) {
                        val snapshot = deliveryApi.findReceipts(rows.map { it.payloadJson })
                        for (row in rows) {
                            when (snapshot?.state(row.batchId)) {
                                com.alex.android_telemetry.telemetry.delivery.api.ReceiptState.EU_DURABLE ->
                                    dao.confirmRuForwarded(row.id, now)
                                com.alex.android_telemetry.telemetry.delivery.api.ReceiptState.ABSENT_BOTH ->
                                    if (dao.requeueUnconfirmedRu(row.id, now) > 0) requeued = true
                                else -> dao.deferRuReceiptCheck(row.id, now)
                            }
                        }
                    }
                    requeued
                },
            )
        }
    }
}