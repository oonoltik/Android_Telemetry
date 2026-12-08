package com.alex.android_telemetry.telemetry.domain

enum class FinishReason(val wireValue: String) {
    MANUAL_STOP("manual_stop"),
    AUTO_STOP("auto_stop"),
    MONITORING_DISABLED("monitoring_disabled"),
    ACCOUNT_CHANGED("account_changed"),
    RECOVERY_STOP("recovery_stop"),
    PROCESS_RESTART("process_restart"),
    UNKNOWN("unknown");

    companion object {
        fun fromIntent(value: String?): FinishReason = entries.firstOrNull { it.name == value } ?: UNKNOWN
    }
}
