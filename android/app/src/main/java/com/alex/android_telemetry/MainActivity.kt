package com.alex.android_telemetry

import com.alex.android_telemetry.telemetry.analytics.UsageAnalytics
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.alex.android_telemetry.telemetry.domain.TrackingMode
import com.alex.android_telemetry.telemetry.domain.TransportMode
import com.alex.android_telemetry.telemetry.domain.model.TelemetryMode
import com.alex.android_telemetry.telemetry.domain.model.TripRuntimeState
import com.alex.android_telemetry.telemetry.driver.AccountDeleteResult
import com.alex.android_telemetry.telemetry.driver.DriverLoginResult
import com.alex.android_telemetry.telemetry.driver.DriverPrepareResult
import com.alex.android_telemetry.telemetry.driver.DriverRegisterResult
import com.alex.android_telemetry.telemetry.service.TelemetryServiceStarter
import com.alex.android_telemetry.ui.theme.Android_TelemetryTheme
import kotlinx.coroutines.launch
import com.alex.android_telemetry.ui.trips.TripsArchiveScreen
import com.alex.android_telemetry.ui.driver.DriverAccountScreen
import com.alex.android_telemetry.ui.permissions.PermissionsBackgroundScreen
import com.alex.android_telemetry.ui.status.RuntimeWarningBanner
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Card

import com.alex.android_telemetry.ui.home.TelemetryHomeScreen
import com.alex.android_telemetry.ui.settings.SettingsScreen

import androidx.compose.runtime.saveable.rememberSaveable

import com.alex.android_telemetry.ui.savefish.SaveFishGameScreen
import com.alex.android_telemetry.ui.video.VideoArchiveScreen
import com.alex.android_telemetry.ui.video.VideoPlayerScreen

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat

import android.content.Context
import com.alex.android_telemetry.core.localization.AppLanguageStore
import com.alex.android_telemetry.ui.guide.DriveTelemetryGuideScreen
import com.alex.android_telemetry.telemetry.domain.FinishReason
import com.alex.android_telemetry.telemetry.domain.model.TripFinishUiState
import com.alex.android_telemetry.telemetry.trips.finish.TripFinishReportBus
import com.alex.android_telemetry.telemetry.trips.api.TripReportDto




class MainActivity : ComponentActivity() {

    private lateinit var graph: TelemetryAppGraph
    private var foregroundStartedAt = 0L
    private var permissionRefreshGeneration by mutableStateOf(0)

    private val essentialPermissionsLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            result.forEach { (permission, granted) ->
                UsageAnalytics.record("permission_result", kind = permission.substringAfterLast('.'), result = if (granted) "granted" else "denied")
            }
            permissionRefreshGeneration++
            Log.d("UI", "essential permissions result=$result")
        }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguageStore.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestEssentialPermissionsIfNeeded()

        graph = TelemetryAppGraph.get(applicationContext)
        val serviceStarter = TelemetryServiceStarter(applicationContext)

        setContent {
            Android_TelemetryTheme {
                val scope = rememberCoroutineScope()
                val state by graph.facade.observeState().collectAsState()



                var driverIdInput by remember {
                    mutableStateOf(graph.driverRepository.getCurrentDriverId().orEmpty())
                }
                var passwordInput by remember { mutableStateOf("") }
                var prepareStatus by remember { mutableStateOf("-") }
                var registerStatus by remember { mutableStateOf("-") }
                var loginStatus by remember { mutableStateOf("-") }
                var deleteStatus by remember { mutableStateOf("-") }
                var showTripsArchive by rememberSaveable { mutableStateOf(false) }
                var showVideoArchive by rememberSaveable { mutableStateOf(false) }

                var selectedVideoId by rememberSaveable { mutableStateOf<String?>(null) }

                var showDriverAccount by rememberSaveable { mutableStateOf(false) }
                var videoRegistration by rememberSaveable {
                    mutableStateOf(com.alex.android_telemetry.ui.video.VideoRegistrationFlow())
                }

                var showPermissionsBackground by rememberSaveable { mutableStateOf(false) }
                var showSettingsScreen by rememberSaveable { mutableStateOf(false) }
                var showDiagnostics by rememberSaveable { mutableStateOf(false) }
                var telemetryRestored by remember { mutableStateOf(graph.recoveryUxStore.consumeTelemetryRestored()) }
                var replayResumed by remember { mutableStateOf(graph.recoveryUxStore.consumeReplayResumed()) }
                var showSaveFishGame by rememberSaveable { mutableStateOf(false) }

                var showDriveTelemetryGuide by rememberSaveable {
                    mutableStateOf(false)
                }

                var reportToOpen by remember { mutableStateOf<TripReportDto?>(null) }

                LaunchedEffect(state.finishUiState, state.lastTripReport?.sessionId) {
                    val report = state.lastTripReport
                    val hasServerReport = state.finishUiState == TripFinishUiState.FINISHED_WITH_REPORT

                    if (hasServerReport && report != null && reportToOpen?.sessionId != report.sessionId) {
                        Log.d("UI", "auto-open server trip report sessionId=${report.sessionId} finishUiState=${state.finishUiState}")
                        reportToOpen = report
                        showTripsArchive = true
                    } else if (state.finishUiState == TripFinishUiState.FINISH_QUEUED && report != null) {
                        Log.d("UI", "skip auto-open queued trip report sessionId=${report.sessionId} finishUiState=${state.finishUiState}")
                    }
                }

                LaunchedEffect(Unit) {
                    TripFinishReportBus.reports.collect { report ->
                        Log.d("UI", "auto-open delivered trip report from bus sessionId=${report.sessionId}")
                        reportToOpen = report
                        showTripsArchive = true
                    }
                }

                if (showTripsArchive) {
                    TripsArchiveScreen(
                        tripApi = graph.tripApi,
                        deviceId = graph.deviceIdProvider.get(),
                        driverId = graph.driverRepository.getCurrentDriverId().orEmpty(),
                        initialReport = reportToOpen,
                        undeliveredBatchCountProvider = graph.undeliveredBatchCountProvider,
                        deliveredBatchCountProvider = graph.deliveredBatchCountProvider,
                        onTripDeliveryCaughtUp = graph.onTripDeliveryCaughtUp,
                        onBack = {
                            showTripsArchive = false
                            reportToOpen = null
                        },
                    )
                    return@Android_TelemetryTheme
                }

                selectedVideoId?.let { videoPath ->
                    VideoPlayerScreen(
                        videoPath = videoPath,
                        onBack = {
                            selectedVideoId = null
                        },
                    )
                    return@Android_TelemetryTheme
                }


                if (showVideoArchive) {
                    VideoArchiveScreen(
                        onBack = {
                            showVideoArchive = false
                        },
                        onOpenVideo = { videoId ->
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("video_play_requested")
                            selectedVideoId = videoId
                        },
                    )
                    return@Android_TelemetryTheme
                }


                if (showDriverAccount) {
                    DriverAccountScreen(
                        state = state,
                        deviceId = graph.deviceIdProvider.get(),
                        driverRepository = graph.driverRepository,
                        driverPrepareManager = graph.driverPrepareManager,
                        driverRegisterManager = graph.driverRegisterManager,
                        driverLoginManager = graph.driverLoginManager,
                        accountDeleteManager = graph.accountDeleteManager,
                        telemetryFacade = graph.facade,
                        videoAttemptId = videoRegistration.attemptId,
                        videoCamera = if (videoRegistration.attemptId != null) {
                            if (videoRegistration.frontCamera) "driver" else "road"
                        } else null,
                        onSuccess = {
                            videoRegistration = videoRegistration.confirm()
                            showDriverAccount = false
                        },
                        onBack = {
                            videoRegistration.attemptId?.let { attempt ->
                                UsageAnalytics.record("video_start_failed", video = attempt,
                                    camera = if (videoRegistration.frontCamera) "driver" else "road",
                                    kind = "registration_cancelled")
                            }
                            videoRegistration = videoRegistration.clear()
                            showDriverAccount = false
                        },
                    )
                    return@Android_TelemetryTheme
                }

                if (showPermissionsBackground) {
                    PermissionsBackgroundScreen(
                        onBack = { showPermissionsBackground = false },
                        onOpenLocationSettings = {
                            startActivity(
                                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                            )
                        },
                        onOpenBatterySettings = {
                            startActivity(
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            )
                        },
                        onOpenAppSettings = {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:$packageName"),
                                )
                            )
                        },
                    )
                    return@Android_TelemetryTheme
                }

                if (showSettingsScreen) {
                    SettingsScreen(
                        currentDriverId = graph.driverRepository.getCurrentDriverId(),
                        currentLanguage = AppLanguageStore.get(this@MainActivity),
                        onLanguageChanged = { language ->
                            UsageAnalytics.record("setting_changed", kind = "language", result = language.name.lowercase())
                            AppLanguageStore.set(this@MainActivity, language)
                            recreate()
                        },
                        onOpenGuide = {
                            showSettingsScreen = false
                            showDriveTelemetryGuide = true
                        },
                        onDone = {
                            showSettingsScreen = false
                        },
                        onOpenDriverAccount = {
                            showSettingsScreen = false
                            showDriverAccount = true
                        },
                        onOpenPermissionsBackground = {
                            showSettingsScreen = false
                            showPermissionsBackground = true
                        },
                        onOpenDiagnostics = {
                            showSettingsScreen = false
                            showDiagnostics = true
                        },
                        onDeleteLocalData = {
                            // TODO: wire local cleanup flow later
                        },
                        onDeleteAccount = {
                            showSettingsScreen = false
                            showDriverAccount = true
                        },
                    )
                    return@Android_TelemetryTheme
                }

                if (showSaveFishGame) {
                    SaveFishGameScreen(
                        deviceId = graph.deviceIdProvider.get(),
                        driverId = graph.driverRepository.getCurrentDriverId(),
                        sessionId = state.sessionId ?: "glass-${System.currentTimeMillis()}",
                        glassGameApi = graph.glassGameApi,
                        onBack = {
                            showSaveFishGame = false
                        },
                    )
                    return@Android_TelemetryTheme
                }

                if (showDriveTelemetryGuide) {
                    DriveTelemetryGuideScreen(
                        onBack = {
                            showDriveTelemetryGuide = false
                        },
                        onStartFirstTrip = {
                            showDriveTelemetryGuide = false
                        },
                    )
                    return@Android_TelemetryTheme
                }

                if (!showDiagnostics) {

                    TelemetryHomeScreen(

                        state = state,
                        deviceId = graph.deviceIdProvider.get(),
                        tripApi = graph.tripApi,
                        currentDriverId = graph.driverRepository.getCurrentDriverId(),
                        permissionRefreshGeneration = permissionRefreshGeneration,
                        resumeVideoAttemptId = videoRegistration.resumeAttemptId,
                        resumeVideoFrontCamera = videoRegistration.frontCamera,
                        onVideoResumeConsumed = { videoRegistration = videoRegistration.clear() },
                        onVideoRegistrationRequested = { attempt, front ->
                            videoRegistration = videoRegistration.begin(attempt, front)
                            showDriverAccount = true
                        },
                        onStartTrip = {
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("trip_start_requested")
                            Log.d("UI", "HOME START BUTTON CLICKED")
                            scope.launch {
                                try {
                                    val driverId = graph.driverRepository.getCurrentDriverId() ?: return@launch
                                    serviceStarter.startTrip(
                                        deviceId = graph.deviceIdProvider.get(),
                                        driverId = driverId,
                                        trackingMode = TrackingMode.SINGLE_TRIP,
                                        transportMode = TransportMode.UNKNOWN,
                                    )
                                    Log.d("UI", "home single trip start invoked")
                                } catch (t: Throwable) {
                                    Log.e("UI", "home single trip start FAILED", t)
                                }
                            }
                        },
                        onStopTrip = {
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("trip_stop_requested")
                            Log.d("UI", "HOME STOP BUTTON CLICKED")
                            scope.launch {
                                try {
                                    serviceStarter.stopTrip(FinishReason.MANUAL_STOP)
                                    Log.d("UI", "home stopTrip() invoked")
                                } catch (t: Throwable) {
                                    Log.e("UI", "home stopTrip() FAILED", t)
                                }
                            }
                        },
                        onDayMonitoringChanged = { enabled ->
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("auto_monitoring_requested", result = if (enabled) "enabled" else "disabled")
                            if (enabled && !canEnableDayMonitoring()) {
                                requestEssentialPermissionsIfNeeded()
                                android.widget.Toast.makeText(this@MainActivity, R.string.home_day_monitoring_permissions, android.widget.Toast.LENGTH_LONG).show()
                            } else {
                                runCatching {
                                    if (enabled) serviceStarter.enableDayMonitoring() else serviceStarter.disableDayMonitoring()
                                }.onFailure { Log.e("DayMonitoring", "toggle failed", it) }
                            }
                        },
                        onOpenDriveTelemetryGuide = {
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("guide_opened")
                            showDriveTelemetryGuide = true
                        },
                        onOpenTripsArchive = {
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("trip_archive_opened")
                            reportToOpen = null
                            showTripsArchive = true
                        },
                        onOpenVideoArchive = {
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("video_archive_opened")
                            showVideoArchive = true
                        },
                        onOpenVideoMode = {
                        },
                        onOpenSaveFishGame = {
                            com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("glass_game_opened")
                            showSaveFishGame = true
                        },
                        onOpenDriverAccount = {
                            showDriverAccount = true
                        },
                        onOpenPermissionsBackground = {
                            UsageAnalytics.record("settings_opened")
                            showSettingsScreen = true
                        },
                        onOpenDiagnostics = {
                            showDiagnostics = true
                        },
                    )

                    return@Android_TelemetryTheme
                }

                DiagnosticsScreen(
                    state = state,
                    currentDriverId = graph.driverRepository.getCurrentDriverId(),

                    telemetryRestored = telemetryRestored,
                    replayResumed = replayResumed,
                    onDismissRecoveryUx = {
                        telemetryRestored = false
                        replayResumed = false
                    },

                    onCloseDiagnostics = {
                        showDiagnostics = false
                    },

                    driverIdInput = driverIdInput,
                    passwordInput = passwordInput,
                    prepareStatus = prepareStatus,
                    registerStatus = registerStatus,
                    loginStatus = loginStatus,
                    deleteStatus = deleteStatus,
                    onDriverIdChanged = { driverIdInput = it },
                    onPasswordChanged = { passwordInput = it },
                    onOpenPermissionsBackground = {
                        showPermissionsBackground = true
                    },

                    onPrepareDriver = {
                        scope.launch {
                            try {
                                val driverId = driverIdInput.trim()
                                if (driverId.isEmpty()) {
                                    prepareStatus = "driver_id is empty"
                                    return@launch
                                }

                                when (val result = graph.driverPrepareManager.prepare(
                                    deviceId = graph.deviceIdProvider.get(),
                                    driverId = driverId,
                                )) {
                                    is DriverPrepareResult.Success -> {
                                        prepareStatus = "ok: ${result.status}"
                                        Log.d(
                                            "DriverPrepare",
                                            "prepare success driverId=${result.driverId} status=${result.status}"
                                        )
                                    }

                                    is DriverPrepareResult.Failed -> {
                                        prepareStatus = "error: ${result.message ?: "unknown"}"
                                        Log.e("DriverPrepare", "prepare failed", result.error)
                                    }
                                }
                            } catch (t: Throwable) {
                                prepareStatus = "error: ${t.message ?: "unknown"}"
                                Log.e("DriverPrepare", "prepare crashed", t)
                            }
                        }
                    },
                    onRegisterDriver = {
                        scope.launch {
                            try {
                                val driverId = driverIdInput.trim()
                                val password = passwordInput

                                if (driverId.isEmpty()) {
                                    registerStatus = "driver_id is empty"
                                    return@launch
                                }

                                if (password.isEmpty()) {
                                    registerStatus = "password is empty"
                                    return@launch
                                }

                                when (val result = graph.driverRegisterManager.register(
                                    deviceId = graph.deviceIdProvider.get(),
                                    driverId = driverId,
                                    password = password,
                                )) {
                                    is DriverRegisterResult.Success -> {
                                        registerStatus = "ok: ${result.status}"
                                        Log.d(
                                            "DriverRegister",
                                            "register success driverId=${result.driverId} status=${result.status}"
                                        )
                                    }

                                    is DriverRegisterResult.Failed -> {
                                        registerStatus = "error: ${result.message ?: "unknown"}"
                                        Log.e("DriverRegister", "register failed", result.error)
                                    }
                                }
                            } catch (t: Throwable) {
                                registerStatus = "error: ${t.message ?: "unknown"}"
                                Log.e("DriverRegister", "register crashed", t)
                            }
                        }
                    },
                    onLoginDriver = {
                        scope.launch {
                            try {
                                val driverId = driverIdInput.trim()
                                val password = passwordInput

                                if (driverId.isEmpty()) {
                                    loginStatus = "driver_id is empty"
                                    return@launch
                                }

                                if (password.isEmpty()) {
                                    loginStatus = "password is empty"
                                    return@launch
                                }

                                val tripActive = state.telemetryMode != TelemetryMode.IDLE
                                if (tripActive) {
                                    Log.d("DriverLogin", "active trip detected, stopping before login")
                                    graph.facade.stopTrip(FinishReason.ACCOUNT_CHANGED)
                                }

                                when (val result = graph.driverLoginManager.login(
                                    deviceId = graph.deviceIdProvider.get(),
                                    driverId = driverId,
                                    password = password,
                                )) {
                                    is DriverLoginResult.Success -> {
                                        loginStatus = "ok: ${result.status}"
                                        Log.d(
                                            "DriverLogin",
                                            "login success driverId=${result.driverId} status=${result.status}"
                                        )
                                    }

                                    is DriverLoginResult.Failed -> {
                                        loginStatus = "error: ${result.message ?: "unknown"}"
                                        Log.e("DriverLogin", "login failed", result.error)
                                    }
                                }
                            } catch (t: Throwable) {
                                loginStatus = "error: ${t.message ?: "unknown"}"
                                Log.e("DriverLogin", "login crashed", t)
                            }
                        }
                    },
                    onDeleteAccount = {
                        scope.launch {
                            try {
                                val driverId = driverIdInput.trim()

                                if (driverId.isEmpty()) {
                                    deleteStatus = "driver_id is empty"
                                    return@launch
                                }

                                val tripActive = state.telemetryMode != TelemetryMode.IDLE
                                if (tripActive) {
                                    Log.d("AccountDelete", "active trip detected, stopping before delete")
                                    graph.facade.stopTrip(FinishReason.ACCOUNT_CHANGED)
                                }

                                when (val result = graph.accountDeleteManager.delete(
                                    deviceId = graph.deviceIdProvider.get(),
                                    driverId = driverId,
                                )) {
                                    is AccountDeleteResult.Success -> {
                                        deleteStatus = "ok: ${result.status}"
                                        driverIdInput = ""
                                        passwordInput = ""
                                        prepareStatus = "-"
                                        registerStatus = "-"
                                        loginStatus = "-"
                                        Log.d(
                                            "AccountDelete",
                                            "delete success driverId=${result.driverId} status=${result.status}"
                                        )
                                    }

                                    is AccountDeleteResult.Failed -> {
                                        deleteStatus = "error: ${result.message ?: "unknown"}"
                                        Log.e("AccountDelete", "delete failed", result.error)
                                    }
                                }
                            } catch (t: Throwable) {
                                deleteStatus = "error: ${t.message ?: "unknown"}"
                                Log.e("AccountDelete", "delete crashed", t)
                            }
                        }
                    },
                    onStartSingleTrip = {
                        Log.d("UI", "SINGLE TRIP BUTTON CLICKED")
                        scope.launch {
                            try {
                                val driverId = driverIdInput.trim().ifEmpty { null }
                                serviceStarter.startTrip(
                                    deviceId = graph.deviceIdProvider.get(),
                                    driverId = driverId,
                                    trackingMode = TrackingMode.SINGLE_TRIP,
                                    transportMode = TransportMode.UNKNOWN,
                                )
                                Log.d("UI", "single trip start invoked")
                            } catch (t: Throwable) {
                                Log.e("UI", "single trip start FAILED", t)
                            }
                        }
                    },
                    onEnableMdMonitoring = {
                        Log.d("UI", "MD MONITORING BUTTON CLICKED")
                        scope.launch {
                            try {
                                serviceStarter.enableDayMonitoring()

                                Log.d("UI", "enableDayMonitoring() invoked")
                            } catch (t: Throwable) {
                                Log.e("UI", "enableDayMonitoring() FAILED", t)
                            }
                        }
                    },
                    onDisableMdMonitoring = {
                        Log.d("UI", "DISABLE MD MONITORING BUTTON CLICKED")
                        scope.launch {
                            try {
                                serviceStarter.disableDayMonitoring()

                                Log.d("UI", "disableDayMonitoring() invoked")
                            } catch (t: Throwable) {
                                Log.e("UI", "disableDayMonitoring() FAILED", t)
                            }
                        }
                    },
                    onStopTrip = {
                        Log.d("UI", "STOP BUTTON CLICKED")
                        scope.launch {
                            try {
                                serviceStarter.stopTrip(FinishReason.MANUAL_STOP)
                                Log.d("UI", "stopTrip() invoked")
                            } catch (t: Throwable) {
                                Log.e("UI", "stopTrip() FAILED", t)
                            }
                        }
                    },
                    onOpenTripsArchive = {
                        reportToOpen = null
                        showTripsArchive = true
                    },

                    onOpenDriverAccount = {
                        showDriverAccount = true
                    },
                    onFlushNow = {
                        Log.d("UI", "FLUSH BUTTON CLICKED")
                        scope.launch {
                            try {
                                graph.facade.flushNow()
                                Log.d("UI", "flushNow() invoked")
                            } catch (t: Throwable) {
                                Log.e("UI", "flushNow() FAILED", t)
                            }
                        }
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        permissionRefreshGeneration++
        foregroundStartedAt = android.os.SystemClock.elapsedRealtime()
        UsageAnalytics.record("app_foreground")
        if (::graph.isInitialized && canEnableDayMonitoring() &&
            !graph.driverRepository.getCurrentDriverId().isNullOrBlank() &&
            graph.dayMonitoringManager.isEnabled() &&
            graph.facade.observeState().value.sessionId == null
        ) {
            runCatching { TelemetryServiceStarter(applicationContext).enableDayMonitoring() }
                .onFailure { Log.e("DayMonitoring", "restore monitor failed", it) }
        }
    }

    override fun onPause() {
        UsageAnalytics.record("app_background", durationMs = foregroundStartedAt.takeIf { it > 0L }?.let { android.os.SystemClock.elapsedRealtime() - it })
        foregroundStartedAt = 0L
        super.onPause()
    }

    private fun canEnableDayMonitoring(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            (!BuildConfig.USES_GMS_ACTIVITY_RECOGNITION || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED)

    private fun requestEssentialPermissionsIfNeeded() {
        val permissions =
            buildList {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                add(Manifest.permission.CAMERA)
                add(Manifest.permission.RECORD_AUDIO)

                if (
                    BuildConfig.USES_GMS_ACTIVITY_RECOGNITION &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ) {
                    add(Manifest.permission.ACTIVITY_RECOGNITION)
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
                .filter {
                    ContextCompat.checkSelfPermission(
                        this,
                        it,
                    ) != PackageManager.PERMISSION_GRANTED
                }

        if (permissions.isNotEmpty()) {
            essentialPermissionsLauncher.launch(
                permissions.toTypedArray()
            )
        }
    }


}

@Composable

private fun DiagnosticsScreen(
    state: TripRuntimeState,
    currentDriverId: String?,
    driverIdInput: String,
    passwordInput: String,
    prepareStatus: String,
    registerStatus: String,
    loginStatus: String,
    deleteStatus: String,
    onDriverIdChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onPrepareDriver: () -> Unit,
    onRegisterDriver: () -> Unit,
    onLoginDriver: () -> Unit,
    onDeleteAccount: () -> Unit,
    onStartSingleTrip: () -> Unit,
    onEnableMdMonitoring: () -> Unit,
    onDisableMdMonitoring: () -> Unit,
    onStopTrip: () -> Unit,
    onFlushNow: () -> Unit,
    onOpenTripsArchive: () -> Unit,
    onOpenDriverAccount: () -> Unit,
    onOpenPermissionsBackground: () -> Unit,
    telemetryRestored: Boolean,
    replayResumed: Boolean,
    onDismissRecoveryUx: () -> Unit,
    onCloseDiagnostics: () -> Unit,
){
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = "Telemetry debug")

        RuntimeWarningBanner(
            state = state,
            currentDriverId = currentDriverId,
        )

        if (telemetryRestored || replayResumed) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Recovery status")

                    if (telemetryRestored) {
                        Text("Telemetry restored after reboot/app restart")
                    }

                    if (replayResumed) {
                        Text("Pending trip replay resumed")
                    }

                    Button(onClick = onDismissRecoveryUx) {
                        Text("Dismiss")
                    }
                }
            }
        }



        HorizontalDivider()

        Button(onClick = onCloseDiagnostics) {
            Text("Back to home")
        }

        OutlinedTextField(
            value = driverIdInput,
            onValueChange = onDriverIdChanged,
            label = { Text("driver_id") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
        )

        OutlinedTextField(
            value = passwordInput,
            onValueChange = onPasswordChanged,
            label = { Text("password") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )

        Button(onClick = onPrepareDriver) {
            Text("Prepare driver")
        }

        Text(text = "prepareStatus: $prepareStatus")

        Button(onClick = onRegisterDriver) {
            Text("Register driver")
        }

        Text(text = "registerStatus: $registerStatus")

        Button(onClick = onLoginDriver) {
            Text("Login driver")
        }

        Text(text = "loginStatus: $loginStatus")

        Button(onClick = onDeleteAccount) {
            Text("Delete account")
        }

        Text(text = "deleteStatus: $deleteStatus")

        HorizontalDivider()

        Text(text = "sessionId: ${state.sessionId ?: "-"}")
        Text(text = "trackingMode: ${state.trackingMode ?: "-"}")
        Text(text = "telemetryMode: ${state.telemetryMode}")
        Text(text = "pendingFinish: ${state.pendingFinish}")
        Text(text = "finishUiState: ${state.finishUiState}")
        Text(text = "lastFinishError: ${state.lastFinishError ?: "-"}")
        Text(text = "lastTripReport.sessionId: ${state.lastTripReport?.sessionId ?: "-"}")
        Text(text = "dayMonitoringEnabled: ${state.dayMonitoringEnabled}")
        Text(text = "dayMonitoringAutoTripActive: ${state.dayMonitoringAutoTripActive}")
        Text(text = "dayMonitoringAutoStartedSessionId: ${state.dayMonitoringAutoStartedSessionId ?: "-"}")
        Text(text = "startedAt: ${state.startedAt ?: "-"}")
        Text(text = "lastSampleAt: ${state.lastSampleAt ?: "-"}")
        Text(text = "lastLocationAt: ${state.lastLocationAt ?: "-"}")
        Text(text = "lastEventAt: ${state.lastEventAt ?: "-"}")
        Text(text = "distanceM: ${"%.2f".format(state.distanceM)}")
        Text(text = "isForegroundCollection: ${state.isForegroundCollection}")

        HorizontalDivider()

        Button(onClick = onOpenDriverAccount) {
            Text("Driver / Account")
        }

        Button(onClick = onOpenTripsArchive) {
            Text("Trips archive")
        }
        Button(onClick = onOpenPermissionsBackground) {
            Text("Permissions / Background")
        }

        Button(onClick = onStartSingleTrip) {
            Text("Single trip")
        }

        Button(onClick = onEnableMdMonitoring) {
            Text("MD monitoring")
        }

        Button(onClick = onDisableMdMonitoring) {
            Text("Disable MD monitoring")
        }

        Button(onClick = onStopTrip) {
            Text("Stop trip")
        }

        Button(onClick = onFlushNow) {
            Text("Flush now")
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun DiagnosticsScreenPreview() {
    Android_TelemetryTheme {
        DiagnosticsScreen(
            onOpenTripsArchive = {},
            onOpenDriverAccount = {},

            state = TripRuntimeState(),
            currentDriverId = null,
            driverIdInput = "analitik7",

            passwordInput = "secret123",
            prepareStatus = "-",
            registerStatus = "-",
            loginStatus = "-",
            deleteStatus = "-",
            onDriverIdChanged = {},
            onPasswordChanged = {},
            onPrepareDriver = {},
            onRegisterDriver = {},
            onLoginDriver = {},
            onDeleteAccount = {},
            onStartSingleTrip = {},
            onEnableMdMonitoring = {},
            onDisableMdMonitoring = {},
            onStopTrip = {},
            onFlushNow = {},
            onOpenPermissionsBackground = {},
            telemetryRestored = false,
            replayResumed = false,
            onDismissRecoveryUx = {},
            onCloseDiagnostics = {},
        )
    }
}