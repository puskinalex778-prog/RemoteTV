package com.tvlink.phone

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class TvTimerMode {
    SLEEP,
    POWER_OFF
}

data class TvTimerState(
    val remainingSeconds: Long = 0L,
    val mode: TvTimerMode = TvTimerMode.SLEEP
)

data class TvTimerWarningEvent(
    val mode: TvTimerMode,
    val secondsLeft: Int
)

object SleepTimerManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var timerJob: Job? = null

    private val _timerState = MutableStateFlow(TvTimerState())
    val timerState: StateFlow<TvTimerState> = _timerState

    private val _warningEvents = MutableSharedFlow<TvTimerWarningEvent>(extraBufferCapacity = 2)
    val warningEvents: SharedFlow<TvTimerWarningEvent> = _warningEvents

    private val _cancelledByTvEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val cancelledByTvEvents: SharedFlow<Unit> = _cancelledByTvEvents

    fun start(minutes: Int, mode: TvTimerMode) {
        cancel(notifyTv = true)
        if (minutes <= 0) return
        val total = minutes * 60L
        _timerState.value = TvTimerState(total, mode)
        var warningSent = false

        timerJob = scope.launch {
            var left = total
            while (left > 0) {
                if (!warningSent && left <= 60L) {
                    warningSent = true
                    val secs = left.toInt()
                    TvClient.sendTimerWarning(mode.name, secs)
                    _warningEvents.tryEmit(TvTimerWarningEvent(mode, secs))
                }
                delay(1000L)
                left--
                _timerState.value = TvTimerState(left, mode)
            }

            TvClient.sendTimerHide()
            executeTimerAction(mode)
        }
    }

    private suspend fun executeTimerAction(mode: TvTimerMode) {
        when (mode) {
            TvTimerMode.SLEEP -> {
                if (AtvRemoteV2Client.isConnected()) {
                    AtvRemoteV2Client.sendKey("SLEEP")
                    delay(350L)
                    AtvRemoteV2Client.sendKey("POWER")
                } else if (TvClient.isConnected()) {
                    TvClient.sendKey("SLEEP")
                }
            }
            TvTimerMode.POWER_OFF -> {
                if (AtvRemoteV2Client.isConnected()) {
                    AtvRemoteV2Client.sendKey("POWER")
                    delay(400L)
                    AtvRemoteV2Client.sendKey("SLEEP")
                } else if (TvClient.isConnected()) {
                    TvClient.sendKey("SHUTDOWN")
                }
            }
        }
    }

    fun cancel(notifyTv: Boolean = true) {
        timerJob?.cancel()
        timerJob = null
        _timerState.value = TvTimerState(0L, _timerState.value.mode)
        if (notifyTv && TvClient.isConnected()) {
            TvClient.sendTimerHide()
        }
    }

    fun onCancelledFromTv() {
        cancel(notifyTv = false)
        _cancelledByTvEvents.tryEmit(Unit)
    }

    fun formatRemaining(seconds: Long): String {
        val m = seconds / 60
        val s = seconds % 60
        return String.format("%02d:%02d", m, s)
    }
}
