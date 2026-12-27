package com.isekaicast.scrcpy

sealed class ScrcpyState {
    data object Idle : ScrcpyState()
    data class Connecting(val stage: String) : ScrcpyState()
    data class Streaming(
        val deviceName: String,
        val width: Int,
        val height: Int,
        val codecLabel: String,
        val transportLabel: String = ""
    ) : ScrcpyState()
    data class Reconnecting(val attempt: Int, val delayMs: Long, val reason: String) : ScrcpyState()
    data class Error(val message: String) : ScrcpyState()
    data object Stopped : ScrcpyState()
}
