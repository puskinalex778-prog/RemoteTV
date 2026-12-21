package com.tvlink.phone

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

object SleepTimerManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var timerJob: Job? = null

    private val _remainingSeconds = MutableStateFlow(0L)
    val remainingSeconds: StateFlow<Long> = _remainingSeconds

    fun start(minutes: Int) {
        cancel()
        if (minutes <= 0) return
        val total = minutes * 60L
        _remainingSeconds.value = total
        timerJob = scope.launch {
            var left = total
            while (left > 0) {
                delay(1000L)
                left--
                _remainingSeconds.value = left
            }
            // Put Android TV to sleep when timer expires
            if (AtvRemoteV2Client.isConnected()) {
                AtvRemoteV2Client.sendKey("SLEEP")
                delay(400L)
                AtvRemoteV2Client.sendKey("POWER")
            } else if (TvClient.isConnected()) {
                TvClient.sendKey("POWER")
            }
        }
    }

    fun cancel() {
        timerJob?.cancel()
        timerJob = null
        _remainingSeconds.value = 0L
    }

    fun formatRemaining(seconds: Long): String {
        val m = seconds / 60
        val s = seconds % 60
        return String.format("%02d:%02d", m, s)
    }
}
