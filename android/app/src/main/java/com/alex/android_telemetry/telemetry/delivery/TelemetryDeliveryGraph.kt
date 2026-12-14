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
) {
    companion object {
        private const val DRAIN_SERVER_CHECK_INTERVAL_MS = 2_000L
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
                finishImmediately = { sessionId ->
                    tripRepository.retryPendingFinishForSession(sessionId)
                },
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

                    val pendingSessions =
                        pendingTripFinishStore.getAll().map { it.sessionId }

                    val blockingDrainSessions = mutableSetOf<String>()
                    val nowMs = System.currentTimeMillis()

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

                        // Older unresolved reports should not generate rapid API polling.
                        val checkInterval = if (nowMs - item.createdAtEpochMs > 60_000L) 60_000L else DRAIN_SERVER_CHECK_INTERVAL_MS
                        val checkDue = nowMs - item.lastServerCheckAtEpochMs >= checkInterval

                        if (!checkDue) {
                            blockingDrainSessions += item.sessionId
                            continue
                        }

                        deliveryDrainPriorityStore.markServerCheck(
                            sessionId = item.sessionId,
                            checkedAtEpochMs = nowMs,
                        )

                        val report = runCatching {
                            tripApi.fetchTripReport(
                                deviceId = item.deviceId,
                                sessionId = item.sessionId,
                                driverId = item.driverId,
                            )
                        }.onFailure { error ->
                            Log.w(
                                "TelemetryDelivery",
                                "drain server catch-up check failed sessionId=${item.sessionId} error=${error.message}",
                                error,
                            )
                        }.getOrNull()

                        val serverBatches = report?.batchesCount ?: -1
                        val serverCaughtUp =
                            report != null && serverBatches >= deliveredBatches

                        Log.d(
                            "TelemetryDelivery",
                            "drain server catch-up check sessionId=${item.sessionId} localPending=$localPending delivered=$deliveredBatches serverBatches=$serverBatches caughtUp=$serverCaughtUp",
                        )

                        if (serverCaughtUp) {
                            deliveryDrainPriorityStore.remove(item.sessionId)
                        } else {
                            blockingDrainSessions += item.sessionId
                        }
                    }

                    val result = buildSet {
                        activeSessionId?.let { add(it) }
                        addAll(pendingSessions)
                        addAll(blockingDrainSessions)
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
                },
            )

            return TelemetryDeliveryGraph(
                processor = processor,
                tripRepository = tripRepository,
                tripApi = tripApi,
            )
        }
    }
}