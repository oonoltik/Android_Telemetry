package com.alex.android_telemetry.telemetry.batching

data class BatchFlushPolicy(
    val maxWindowMs: Long = 15_000,
    // Canonical telemetry frame stream is capped at 50 Hz.
    // 50 frames/s * 15 s = 750 frames per normal batch window.
    val maxFrames: Int = 750,
)