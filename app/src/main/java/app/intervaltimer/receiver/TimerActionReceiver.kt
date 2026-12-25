package app.intervaltimer.receiver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.RemoteInput
import app.intervaltimer.appContainer

/**
 * Handles notification buttons and smartwatch quick replies. Broadcast actions run without
 * unlocking the device, which is what makes resetting from the lock screen possible.
 */
class TimerActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = context.appContainer
        val controller = container.controller
        when (intent.action) {
            ACTION_PAUSE -> controller.pause()
            ACTION_RESUME -> controller.resume()
            ACTION_RESTART -> controller.restart()
            ACTION_SILENCE -> controller.silence()
            ACTION_STOP -> controller.stop()
            ACTION_WATCH_REPLY -> handleWatchReply(container, intent)
        }
    }

    private fun handleWatchReply(container: app.intervaltimer.AppContainer, intent: Intent) {
        container.notifications.cancelTestAlert()
        val text = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(EXTRA_WATCH_REPLY)
            ?.toString()
            ?.trim()
            .orEmpty()
        val controller = container.controller
        when {
            text.contains("停") || text.equals("stop", ignoreCase = true) -> controller.stop()
            text.contains("关") || text.contains("静") -> controller.silence()
            else -> controller.restart()
        }
    }

    companion object {
        const val ACTION_PAUSE = "app.intervaltimer.action.PAUSE"
        const val ACTION_RESUME = "app.intervaltimer.action.RESUME"
        const val ACTION_RESTART = "app.intervaltimer.action.RESTART"
        const val ACTION_SILENCE = "app.intervaltimer.action.SILENCE"
        const val ACTION_STOP = "app.intervaltimer.action.STOP"
        const val ACTION_WATCH_REPLY = "app.intervaltimer.action.WATCH_REPLY"
        const val EXTRA_WATCH_REPLY = "watch_reply_text"

        private val requestCodes = mapOf(
            ACTION_PAUSE to 300,
            ACTION_RESUME to 301,
            ACTION_RESTART to 302,
            ACTION_SILENCE to 303,
            ACTION_STOP to 304,
        )
        private const val REQUEST_WATCH_REPLY = 305

        fun pendingIntent(context: Context, action: String): PendingIntent = PendingIntent.getBroadcast(
            context,
            requestCodes.getValue(action),
            Intent(context, TimerActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** RemoteInput actions require a mutable PendingIntent with an explicit target Intent. */
        fun watchReplyPendingIntent(context: Context): PendingIntent {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            return PendingIntent.getBroadcast(
                context,
                REQUEST_WATCH_REPLY,
                Intent(context, TimerActionReceiver::class.java).setAction(ACTION_WATCH_REPLY),
                flags,
            )
        }
    }
}
