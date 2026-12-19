package com.habib.storage

internal const val VIDEO_SEEK_STEP_MS = 5_000

internal fun videoSeekTarget(
    currentPositionMs: Int,
    durationMs: Int,
    seekBackward: Boolean
): Int {
    val delta = if (seekBackward) -VIDEO_SEEK_STEP_MS else VIDEO_SEEK_STEP_MS
    return (currentPositionMs.toLong() + delta)
        .coerceIn(0L, durationMs.coerceAtLeast(0).toLong())
        .toInt()
}
