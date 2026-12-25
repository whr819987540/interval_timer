package app.intervaltimer.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import app.intervaltimer.R
import app.intervaltimer.receiver.TimerActionReceiver
import app.intervaltimer.timer.DurationFormat
import app.intervaltimer.timer.RoundCompletedEvent
import app.intervaltimer.timer.TimerMachine
import app.intervaltimer.timer.TimerState
import app.intervaltimer.ui.AlarmActivity
import app.intervaltimer.ui.MainActivity

/**
 * Builds the foreground-service notification and the non-ongoing alert push notification.
 *
 * The foreground service always stays on [ID_RUNNING] ([CHANNEL_RUNNING], low-importance ongoing),
 * so smartwatches ignore the once-per-second countdown updates. Round completions are posted
 * separately via [NotificationManagerCompat.notify] on [CHANNEL_ALERT] as regular, non-ongoing
 * notifications so companion apps (such as Huawei Health) reliably mirror them to wearables.
 * Every action is a broadcast so buttons work from the lock screen without unlocking the phone.
 */
class TimerNotifications(private val context: Context) {
    private var lastAlertTag: String? = null
    private var lastTestTag: String? = null

    fun createChannels() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel(LEGACY_CHANNEL_ALERT)
        val running = NotificationChannel(
            CHANNEL_RUNNING,
            context.getString(R.string.channel_running),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.channel_running_desc)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        // Vibration and sound are played by Alerter so they follow the in-app settings.
        val alert = NotificationChannel(
            CHANNEL_ALERT,
            context.getString(R.string.channel_alert),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.channel_alert_desc)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannels(listOf(running, alert))
    }

    /**
     * Ongoing foreground-service notification. Remaining time goes in the title, which every ROM
     * shows on the lock screen and in the shade. (The platform chronometer lives in the header,
     * which several ROMs hide.) [TimerService] re-posts this every second while running.
     */
    fun buildForeground(state: TimerState, autoRepeat: Boolean = false): Notification {
        val res = context.resources
        val builder = NotificationCompat.Builder(context, CHANNEL_RUNNING)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setColor(ContextCompat.getColor(context, R.color.brand_red))
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(if (state is TimerState.Finished) alertScreen() else openApp())

        when (state) {
            is TimerState.Running -> {
                val remaining = TimerMachine.remainingMs(state, SystemClock.elapsedRealtime())
                builder
                    .setContentTitle(res.getString(R.string.notif_running_title, DurationFormat.clock(remaining)))
                    .setContentText(roundSummary(state.round, state.totalMs, autoRepeat))
                    .setProgress(PROGRESS_MAX, elapsedProgress(remaining, state.totalMs), false)
                    .addAction(R.drawable.ic_pause, res.getString(R.string.action_pause), action(TimerActionReceiver.ACTION_PAUSE))
                    .addAction(R.drawable.ic_replay, res.getString(R.string.action_restart_round), action(TimerActionReceiver.ACTION_RESTART))
                    .addAction(R.drawable.ic_stop, res.getString(R.string.action_stop), action(TimerActionReceiver.ACTION_STOP))
            }
            is TimerState.Paused -> builder
                .setContentTitle(res.getString(R.string.notif_paused_title, DurationFormat.clock(state.remainingMs)))
                .setContentText(roundSummary(state.round, state.totalMs, autoRepeat))
                .setProgress(PROGRESS_MAX, elapsedProgress(state.remainingMs, state.totalMs), false)
                .addAction(R.drawable.ic_play, res.getString(R.string.action_resume), action(TimerActionReceiver.ACTION_RESUME))
                .addAction(R.drawable.ic_replay, res.getString(R.string.action_restart_round), action(TimerActionReceiver.ACTION_RESTART))
                .addAction(R.drawable.ic_stop, res.getString(R.string.action_stop), action(TimerActionReceiver.ACTION_STOP))
            is TimerState.Finished -> {
                builder
                    .setContentTitle(res.getString(R.string.notif_done_title, state.round))
                    .setContentText(res.getString(R.string.notif_done_text, DurationFormat.label(res, state.totalMs), state.round + 1))
                    .addAction(R.drawable.ic_replay, res.getString(R.string.action_reset), action(TimerActionReceiver.ACTION_RESTART))
                if (state.alerting) {
                    builder.addAction(R.drawable.ic_notifications_off, res.getString(R.string.action_silence), action(TimerActionReceiver.ACTION_SILENCE))
                }
                builder.addAction(R.drawable.ic_stop, res.getString(R.string.action_stop), action(TimerActionReceiver.ACTION_STOP))
            }
            TimerState.Idle -> builder.setContentTitle(res.getString(R.string.app_name))
        }
        return builder.build()
    }

    /**
     * Non-ongoing alert notification posted each time a round completes (and on repeated pulses
     * when configured). Uses a fresh tag per post (while cancelling the previous tag) so smartwatch
     * bridges treat every post as a new vibration alert without piling up stale items in the shade.
     */
    @Synchronized
    fun postRoundAlert(
        event: RoundCompletedEvent,
        wakeScreen: Boolean,
        alerting: Boolean,
        pulse: Int = 1,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = NotificationManagerCompat.from(context)
        lastAlertTag?.let { manager.cancel(it, ID_ALERT) }
        val tag = "round_${event.id}_p$pulse"
        manager.notify(tag, ID_ALERT, buildRoundAlert(event, wakeScreen && pulse == 1, alerting, pulse))
        lastAlertTag = tag
    }

    @Synchronized
    fun cancelRoundAlert() {
        val manager = NotificationManagerCompat.from(context)
        lastAlertTag?.let { manager.cancel(it, ID_ALERT) }
        lastAlertTag = null
        manager.cancel(ID_ALERT)
    }

    /** Sends a one-shot non-ongoing notification (with RemoteInput) to test watch push & reply. */
    @Synchronized
    fun postTestAlert(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = NotificationManagerCompat.from(context)
        lastTestTag?.let { manager.cancel(it, ID_TEST_ALERT) }
        val tag = "test_${SystemClock.elapsedRealtime()}"
        val reply = watchReplyAction()
        val notification = alertBaseBuilder()
            .setContentTitle(context.getString(R.string.notif_test_title))
            .setContentText(context.getString(R.string.notif_test_text))
            .setContentIntent(openApp())
            .addAction(reply)
            .extend(NotificationCompat.WearableExtender().addAction(reply))
            .build()
        manager.notify(tag, ID_TEST_ALERT, notification)
        lastTestTag = tag
        return true
    }

    @Synchronized
    fun cancelTestAlert() {
        val manager = NotificationManagerCompat.from(context)
        lastTestTag?.let { manager.cancel(it, ID_TEST_ALERT) }
        lastTestTag = null
    }

    private fun buildRoundAlert(
        event: RoundCompletedEvent,
        wakeScreen: Boolean,
        alerting: Boolean,
        pulse: Int,
    ): Notification {
        val res = context.resources
        val duration = DurationFormat.label(res, event.totalMs)
        val repeatSuffix = if (pulse > 1) res.getString(R.string.notif_repeat_suffix, pulse) else ""
        val reply = watchReplyAction()
        val builder = alertBaseBuilder()
            .extend(NotificationCompat.WearableExtender().addAction(reply))
        if (event.autoContinued) {
            builder
                .setContentTitle(res.getString(R.string.notif_auto_done_title, event.completedRound))
                .setContentText(res.getString(R.string.notif_auto_done_text, duration, event.completedRound + 1) + repeatSuffix)
                .setContentIntent(openApp())
                .addAction(reply)
                .addAction(R.drawable.ic_stop, res.getString(R.string.action_stop), action(TimerActionReceiver.ACTION_STOP))
        } else {
            val screen = alertScreen()
            builder
                .setContentTitle(res.getString(R.string.notif_done_title, event.completedRound))
                .setContentText(res.getString(R.string.notif_done_text, duration, event.completedRound + 1) + repeatSuffix)
                .setContentIntent(screen)
                .addAction(R.drawable.ic_replay, res.getString(R.string.action_reset), action(TimerActionReceiver.ACTION_RESTART))
                .addAction(reply)
            if (wakeScreen) {
                // Lights up the screen with AlarmActivity when locked; a heads-up otherwise.
                builder.setFullScreenIntent(screen, true)
            }
            if (alerting) {
                builder.addAction(R.drawable.ic_notifications_off, res.getString(R.string.action_silence), action(TimerActionReceiver.ACTION_SILENCE))
            } else {
                builder.addAction(R.drawable.ic_stop, res.getString(R.string.action_stop), action(TimerActionReceiver.ACTION_STOP))
            }
        }
        return builder.build()
    }

    private fun watchReplyAction(): NotificationCompat.Action {
        val res = context.resources
        val remoteInput = RemoteInput.Builder(TimerActionReceiver.EXTRA_WATCH_REPLY)
            .setLabel(res.getString(R.string.action_watch_reply_hint))
            .setChoices(arrayOf(res.getString(R.string.action_reset), res.getString(R.string.action_stop)))
            .build()
        return NotificationCompat.Action.Builder(
            R.drawable.ic_replay,
            res.getString(R.string.action_watch_reply),
            TimerActionReceiver.watchReplyPendingIntent(context),
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(true)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    private fun alertBaseBuilder() = NotificationCompat.Builder(context, CHANNEL_ALERT)
        .setSmallIcon(R.drawable.ic_stat_timer)
        .setColor(ContextCompat.getColor(context, R.color.brand_red))
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(NotificationCompat.PRIORITY_MAX)
        .setOngoing(false)
        .setAutoCancel(true)
        .setOnlyAlertOnce(false)
        .setLocalOnly(false)
        .setShowWhen(true)
        .setWhen(System.currentTimeMillis())
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

    private fun roundSummary(round: Int, totalMs: Long, autoRepeat: Boolean): String {
        val res = context.resources
        val total = DurationFormat.label(res, totalMs)
        return if (autoRepeat) {
            res.getString(R.string.notif_round_total_auto, round, total)
        } else {
            res.getString(R.string.notif_round_total, round, total)
        }
    }

    private fun elapsedProgress(remainingMs: Long, totalMs: Long): Int =
        (PROGRESS_MAX * (1 - remainingMs.toDouble() / totalMs.coerceAtLeast(1))).toInt().coerceIn(0, PROGRESS_MAX)

    private fun alertScreen(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_ALERT_SCREEN,
        Intent(context, AlarmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN_APP,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(action: String): PendingIntent = TimerActionReceiver.pendingIntent(context, action)

    companion object {
        const val CHANNEL_RUNNING = "timer_running"
        const val CHANNEL_ALERT = "timer_push_alert"
        private const val LEGACY_CHANNEL_ALERT = "timer_alert"
        const val ID_RUNNING = 1
        const val ID_ALERT = 2
        const val ID_TEST_ALERT = 3
        private const val PROGRESS_MAX = 1000
        private const val REQUEST_OPEN_APP = 200
        private const val REQUEST_ALERT_SCREEN = 201
    }
}
