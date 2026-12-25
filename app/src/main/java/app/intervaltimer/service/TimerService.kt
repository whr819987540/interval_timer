package app.intervaltimer.service

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.intervaltimer.appContainer
import app.intervaltimer.settings.VibrationMode
import app.intervaltimer.timer.RoundCompletedEvent
import app.intervaltimer.timer.TimerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while a session is active and renders [TimerState] as a notification
 * and as the time-up alert. It never changes the state on its own except through the controller.
 */
class TimerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container by lazy { appContainer }
    private var lastStartId = 0
    private var lastHandledEventId = 0L
    private var countdownJob: Job? = null
    private var autoSilenceJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        scope.launch { container.controller.state.collect(::render) }
        scope.launch { container.controller.roundCompleted.collect(::onRoundCompleted) }
        scope.launch {
            container.settings.alert.collect {
                val state = container.controller.state.value
                if (state !is TimerState.Idle) updateForegroundNotification(state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        lastStartId = startId
        // Every startForegroundService() call must be answered with startForeground().
        val state = container.controller.state.value
        promote(state)
        if (state is TimerState.Idle) shutDown()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        stopAlert()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun render(state: TimerState) {
        countdownJob?.cancel()
        if (state is TimerState.Idle) {
            stopAlert()
            container.notifications.cancelRoundAlert()
            shutDown()
            return
        }
        promote(state)
        when (state) {
            is TimerState.Running -> countdownJob = scope.launch { countDown(state) }
            is TimerState.Paused -> stopAlert()
            is TimerState.Finished -> {
                if (state.alerting) {
                    // Process restarted in Finished(alerting=true) without a fresh RoundCompletedEvent.
                    if (container.controller.roundCompleted.value == null) startAlert(autoContinued = false)
                } else {
                    stopAlert()
                }
            }
            TimerState.Idle -> Unit
        }
    }

    private fun onRoundCompleted(event: RoundCompletedEvent?) {
        if (event == null) {
            container.notifications.cancelRoundAlert()
            if (container.controller.state.value !is TimerState.Finished) stopAlert()
            return
        }
        if (event.id == lastHandledEventId) return
        lastHandledEventId = event.id
        val settings = container.settings.alert.value
        container.notifications.postRoundAlert(
            event = event,
            wakeScreen = settings.wakeScreen,
            alerting = !event.autoContinued && settings.hasPhoneOutput,
        )
        startAlert(autoContinued = event.autoContinued)
    }

    /**
     * Re-posts the notification each time the displayed second changes, then reports time up as a
     * backup for the AlarmManager alarm. While the CPU sleeps (screen off) the delay simply
     * stretches; the next update after wake-up shows the correct time again.
     */
    private suspend fun countDown(state: TimerState.Running) {
        while (true) {
            val remaining = state.endAtElapsed - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            delay((remaining - 1) % 1000 + 1)
            if (state.endAtElapsed > SystemClock.elapsedRealtime()) updateForegroundNotification(state)
        }
        container.controller.onTimeUp()
    }

    private fun updateForegroundNotification(state: TimerState) {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return
        val autoRepeat = container.settings.alert.value.autoRepeat
        NotificationManagerCompat.from(this).notify(
            TimerNotifications.ID_RUNNING,
            container.notifications.buildForeground(state, autoRepeat),
        )
    }

    private fun promote(state: TimerState) {
        val autoRepeat = container.settings.alert.value.autoRepeat
        val notification = container.notifications.buildForeground(state, autoRepeat)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, TimerNotifications.ID_RUNNING, notification, type)
        } catch (e: IllegalStateException) {
            // Android 12+ may refuse when the system restarts this sticky service in the
            // background. The exact alarm will start the service again when time is up.
            Log.w(TAG, "startForeground not allowed", e)
            shutDown()
        }
    }

    private fun startAlert(autoContinued: Boolean) {
        autoSilenceJob?.cancel()
        autoSilenceJob = null
        val settings = container.settings.alert.value
        container.alerter.start(settings, forceCount = autoContinued)
        if (!settings.hasPhoneOutput) return
        if (autoContinued) {
            autoSilenceJob = scope.launch {
                delay(Alerter.durationMs(settings.vibrationCount))
                stopAlert()
            }
        } else if (settings.mode != VibrationMode.CONTINUOUS) {
            autoSilenceJob = scope.launch {
                delay(Alerter.durationMs(settings.vibrationCount))
                container.controller.silence()
            }
        }
    }

    private fun stopAlert() {
        autoSilenceJob?.cancel()
        autoSilenceJob = null
        container.alerter.stop()
    }

    private fun shutDown() {
        isRunning = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Using the start id keeps the service alive if a newer start request is already queued.
        stopSelf(lastStartId)
    }

    companion object {
        private const val TAG = "TimerService"

        @Volatile
        var isRunning = false
            private set

        /**
         * Starts the service. With [force], a running service also re-posts its notification;
         * only use that from the foreground, where starting a foreground service is always allowed.
         */
        fun start(context: Context, force: Boolean = false) {
            if (isRunning && !force) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, TimerService::class.java))
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException: started from a context without a
                // background-start exemption. The alarm and notification still drive the session.
                Log.w(TAG, "Could not start foreground service", e)
            }
        }
    }
}
