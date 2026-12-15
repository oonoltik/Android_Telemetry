package com.alex.android_telemetry.telemetry.service

object TelemetryServiceActions {
    const val ACTION_START_TRIP =
        "com.alex.android_telemetry.action.START_TRIP"

    const val ACTION_STOP_TRIP =
        "com.alex.android_telemetry.action.STOP_TRIP"

    const val ACTION_RECOVER_TRIP =
        "com.alex.android_telemetry.action.RECOVER_TRIP"

    const val ACTION_ENABLE_DAY_MONITORING =
        "com.alex.android_telemetry.action.ENABLE_DAY_MONITORING"

    const val ACTION_DISABLE_DAY_MONITORING =
        "com.alex.android_telemetry.action.DISABLE_DAY_MONITORING"

    const val ACTION_AUTO_START_TRIP =
        "com.alex.android_telemetry.action.AUTO_START_TRIP"

    const val ACTION_AUTO_STOP_TRIP =
        "com.alex.android_telemetry.action.AUTO_STOP_TRIP"

    const val EXTRA_DEVICE_ID =
        "com.alex.android_telemetry.extra.DEVICE_ID"

    const val EXTRA_DRIVER_ID =
        "com.alex.android_telemetry.extra.DRIVER_ID"

    const val EXTRA_TRACKING_MODE =
        "com.alex.android_telemetry.extra.TRACKING_MODE"

    const val EXTRA_TRANSPORT_MODE =
        "com.alex.android_telemetry.extra.TRANSPORT_MODE"

    const val EXTRA_EXPECTED_SESSION_ID = "com.alex.android_telemetry.extra.EXPECTED_SESSION_ID"

    const val EXTRA_FINISH_REASON =
        "com.alex.android_telemetry.extra.FINISH_REASON"
}