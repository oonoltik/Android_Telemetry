package com.alex.android_telemetry.ui.video

import java.io.Serializable

/** Contains only an ephemeral attempt ID and the selected camera, never account credentials. */
internal data class VideoRegistrationFlow(
    val attemptId: String? = null,
    val frontCamera: Boolean = false,
    val confirmed: Boolean = false,
) : Serializable {
    val resumeAttemptId: String?
        get() = attemptId.takeIf { confirmed }

    fun begin(id: String, front: Boolean) = VideoRegistrationFlow(id, front, false)
    fun confirm() = if (attemptId == null) this else copy(confirmed = true)
    fun clear() = VideoRegistrationFlow()
}

internal enum class VideoStartGate(val reason: String?) {
    READY(null), BUSY("video_busy"), DRIVER_MISSING("driver_missing"),
    CAMERA_PERMISSION_MISSING("camera_permission_missing");

    companion object {
        fun evaluate(busy: Boolean, hasDriver: Boolean, cameraGranted: Boolean): VideoStartGate =
            when {
                busy -> BUSY
                !hasDriver -> DRIVER_MISSING
                !cameraGranted -> CAMERA_PERMISSION_MISSING
                else -> READY
            }
    }
}
