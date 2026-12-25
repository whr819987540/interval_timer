package app.intervaltimer.service

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.intervaltimer.appContainer
import app.intervaltimer.settings.PushRepeatMode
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
    private var pushRepeatJob: Job? = null
    private var pushWakeLock: PowerManager.WakeLock? = null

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
            stopPushRepeat()
            container.notifications.cancelRoundAlert()
            if (container.controller.state.value !is TimerState.Finished) stopAlert()
            return
        }
        if (event.id == lastHandledEventId) return
        lastHandledEventId = event.id
        stopAlert()
        val settings = container.settings.alert.value
        val alerting = !event.autoContinued && settings.hasOngoingManualAlert
        container.notifications.postRoundAlert(
            event = event,
            wakeScreen = settings.wakeScreen,
            alerting = alerting,
            pulse = 1,
        )
        startAlert(autoContinued = event.autoContinued)
        startPushRepeat(event, alerting)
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
                stopPhoneAlert()
            }
        } else if (settings.mode != VibrationMode.CONTINUOUS) {
            autoSilenceJob = scope.launch {
                delay(Alerter.durationMs(settings.vibrationCount))
                stopPhoneAlert()
                if (pushRepeatJob?.isActive != true) container.controller.silence()
            }
        }
    }

    private fun startPushRepeat(event: RoundCompletedEvent, alerting: Boolean) {
        stopPushRepeat()
        val settings = container.settings.alert.value
        val totalPushes = when (settings.pushRepeat) {
            PushRepeatMode.ONCE -> 1
            PushRepeatMode.COUNT -> settings.pushRepeatCount
            PushRepeatMode.CONTINUOUS -> if (event.autoContinued) settings.pushRepeatCount else MAX_CONTINUOUS_PUSH_COUNT
        }
        if (totalPushes <= 1) return

        val intervalMs = settings.pushRepeatIntervalSec * 1_000L
        // Keep CPU awake between repeated pushes while the phone screen is off.
        val timeoutMs = ((totalPushes - 1) * intervalMs + PUSH_WAKE_LOCK_SLACK_MS)
            .coerceAtMost(MAX_PUSH_WAKE_LOCK_MS)
        val powerManager = getSystemService(PowerManager::class.java)
        pushWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntervalTimer:pushRepeat").apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
        pushRepeatJob = scope.launch {
            try {
                for (pulse in 2..totalPushes) {
                    delay(intervalMs)
                    val current = container.controller.state.value
                    val keepGoing = if (event.autoContinued) {
                        current is TimerState.Running
                    } else {
                        current is TimerState.Finished && current.alerting
                    }
                    if (!keepGoing) break
                    container.notifications.postRoundAlert(
                        event = event,
                        wakeScreen = false,
                        alerting = alerting,
                        pulse = pulse,
                    )
                }
            } finally {
                releasePushWakeLock()
            }
            if (!event.autoContinued && !container.alerter.isActive) {
                container.controller.silence()
            }
        }
    }

    private fun stopPhoneAlert() {
        autoSilenceJob?.cancel()
        autoSilenceJob = null
        container.alerter.stop()
    }

    private fun stopPushRepeat() {
        pushRepeatJob?.cancel()
        pushRepeatJob = null
        releasePushWakeLock()
    }

    private fun releasePushWakeLock() {
        pushWakeLock?.takeIf { it.isHeld }?.release()
        pushWakeLock = null
    }

    private fun stopAlert() {
        stopPhoneAlert()
        stopPushRepeat()
    }

    private fun shutDown() {
        isRunning = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Using the start id keeps the service alive if a newer start request is already queued.
        stopSelf(lastStartId)
    }

    companion object {
        private const val TAG = "TimerService"
        private const val PUSH_WAKE_LOCK_SLACK_MS = 5_000L
        private const val MAX_PUSH_WAKE_LOCK_MS = 30 * 60_000L
        private const val MAX_CONTINUOUS_PUSH_COUNT = 30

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
