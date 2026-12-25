package app.intervaltimer.settings

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VibrationMode {
    /** Do not vibrate the phone; rely on the alert notification (e.g. mirrored to a watch). */
    NONE,

    /** Vibrate [AlertSettings.vibrationCount] pulses, then stop on its own. */
    COUNT,

    /** Vibrate until the user resets, silences or stops the timer. */
    CONTINUOUS,
}

enum class PushRepeatMode {
    /** Post one notification when a round finishes. */
    ONCE,

    /** Re-post a fresh notification [AlertSettings.pushRepeatCount] times so a watch vibrates multiple times. */
    COUNT,

    /** Keep re-posting every [AlertSettings.pushRepeatIntervalSec] s (up to a safety cap) until reset/silenced/stopped. */
    CONTINUOUS,
}

data class AlertSettings(
    val mode: VibrationMode = VibrationMode.COUNT,
    val vibrationCount: Int = DEFAULT_COUNT,
    val sound: Boolean = false,
    val wakeScreen: Boolean = true,
    val autoRepeat: Boolean = false,
    val pushRepeat: PushRepeatMode = PushRepeatMode.ONCE,
    val pushRepeatCount: Int = DEFAULT_PUSH_COUNT,
    val pushRepeatIntervalSec: Int = DEFAULT_PUSH_INTERVAL_SEC,
) {
    /** Whether the phone itself produces vibration or audio output when time is up. */
    val hasPhoneOutput: Boolean get() = mode != VibrationMode.NONE || sound

    /** Whether a manual-mode completion has an ongoing alert (phone or repeated watch push) to silence. */
    val hasOngoingManualAlert: Boolean get() = hasPhoneOutput || pushRepeat != PushRepeatMode.ONCE

    companion object {
        const val DEFAULT_COUNT = 5
        const val MIN_COUNT = 1
        const val MAX_COUNT = 30
        const val DEFAULT_PUSH_COUNT = 3
        const val MIN_PUSH_COUNT = 2
        const val MAX_PUSH_COUNT = 20
        const val DEFAULT_PUSH_INTERVAL_SEC = 4
        const val MIN_PUSH_INTERVAL_SEC = 2
        const val MAX_PUSH_INTERVAL_SEC = 30
    }
}

class SettingsRepository(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _alert = MutableStateFlow(readAlert())
    val alert: StateFlow<AlertSettings> = _alert.asStateFlow()

    fun updateAlert(transform: (AlertSettings) -> AlertSettings) {
        val next = transform(_alert.value).let {
            it.copy(
                vibrationCount = it.vibrationCount.coerceIn(AlertSettings.MIN_COUNT, AlertSettings.MAX_COUNT),
                pushRepeatCount = it.pushRepeatCount.coerceIn(AlertSettings.MIN_PUSH_COUNT, AlertSettings.MAX_PUSH_COUNT),
                pushRepeatIntervalSec = it.pushRepeatIntervalSec.coerceIn(
                    AlertSettings.MIN_PUSH_INTERVAL_SEC,
                    AlertSettings.MAX_PUSH_INTERVAL_SEC,
                ),
            )
        }
        _alert.value = next
        prefs.edit {
            putString(KEY_MODE, next.mode.name)
            putInt(KEY_COUNT, next.vibrationCount)
            putBoolean(KEY_SOUND, next.sound)
            putBoolean(KEY_WAKE_SCREEN, next.wakeScreen)
            putBoolean(KEY_AUTO_REPEAT, next.autoRepeat)
            putString(KEY_PUSH_REPEAT, next.pushRepeat.name)
            putInt(KEY_PUSH_REPEAT_COUNT, next.pushRepeatCount)
            putInt(KEY_PUSH_REPEAT_INTERVAL_SEC, next.pushRepeatIntervalSec)
        }
    }

    /** Duration of the most recently started countdown, used to pre-fill the keypad. */
    var lastDurationMs: Long
        get() = prefs.getLong(KEY_LAST_DURATION, DEFAULT_DURATION_MS)
        set(value) = prefs.edit { putLong(KEY_LAST_DURATION, value) }

    /**
     * Returns true exactly once: the first time the app may show the system notification
     * permission dialog. Afterwards callers send the user to system settings instead, because the
     * dialog does not reappear once denied.
     */
    fun consumeNotificationPrompt(): Boolean {
        if (prefs.getBoolean(KEY_NOTIFICATION_PROMPTED, false)) return false
        prefs.edit { putBoolean(KEY_NOTIFICATION_PROMPTED, true) }
        return true
    }

    private fun readAlert() = AlertSettings(
        mode = VibrationMode.entries.firstOrNull { it.name == prefs.getString(KEY_MODE, null) }
            ?: VibrationMode.COUNT,
        vibrationCount = prefs.getInt(KEY_COUNT, AlertSettings.DEFAULT_COUNT)
            .coerceIn(AlertSettings.MIN_COUNT, AlertSettings.MAX_COUNT),
        sound = prefs.getBoolean(KEY_SOUND, false),
        wakeScreen = prefs.getBoolean(KEY_WAKE_SCREEN, true),
        autoRepeat = prefs.getBoolean(KEY_AUTO_REPEAT, false),
        pushRepeat = when (val raw = prefs.getString(KEY_PUSH_REPEAT, null)) {
            "BURST" -> PushRepeatMode.COUNT
            else -> PushRepeatMode.entries.firstOrNull { it.name == raw } ?: PushRepeatMode.ONCE
        },
        pushRepeatCount = prefs.getInt(KEY_PUSH_REPEAT_COUNT, AlertSettings.DEFAULT_PUSH_COUNT)
            .coerceIn(AlertSettings.MIN_PUSH_COUNT, AlertSettings.MAX_PUSH_COUNT),
        pushRepeatIntervalSec = prefs.getInt(KEY_PUSH_REPEAT_INTERVAL_SEC, AlertSettings.DEFAULT_PUSH_INTERVAL_SEC)
            .coerceIn(AlertSettings.MIN_PUSH_INTERVAL_SEC, AlertSettings.MAX_PUSH_INTERVAL_SEC),
    )

    private companion object {
        const val KEY_MODE = "alert_mode"
        const val KEY_COUNT = "vibration_count"
        const val KEY_SOUND = "alert_sound"
        const val KEY_WAKE_SCREEN = "wake_screen"
        const val KEY_AUTO_REPEAT = "auto_repeat"
        const val KEY_PUSH_REPEAT = "push_repeat"
        const val KEY_PUSH_REPEAT_COUNT = "push_repeat_count"
        const val KEY_PUSH_REPEAT_INTERVAL_SEC = "push_repeat_interval_sec"
        const val KEY_LAST_DURATION = "last_duration_ms"
        const val KEY_NOTIFICATION_PROMPTED = "notification_prompted"
        const val DEFAULT_DURATION_MS = 5 * 60_000L
    }
}
