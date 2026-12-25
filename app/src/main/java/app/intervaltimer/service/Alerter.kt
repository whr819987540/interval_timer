package app.intervaltimer.service

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import app.intervaltimer.settings.AlertSettings
import app.intervaltimer.settings.VibrationMode

/** Plays the time-up alert: vibration pulses and, optionally, the default alarm sound. */
class Alerter(private val context: Context) {
    private val vibrator: Vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            context.getSystemService(Vibrator::class.java)
        }
    private val powerManager = context.getSystemService(PowerManager::class.java)

    private var ringtone: Ringtone? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenLock: PowerManager.WakeLock? = null

    var isActive = false
        private set

    fun start(settings: AlertSettings, forceCount: Boolean = false) {
        stop()
        if (settings.wakeScreen) wakeScreen()
        if (!settings.hasPhoneOutput) return
        isActive = true
        val continuous = settings.mode == VibrationMode.CONTINUOUS && !forceCount
        val effect = when (settings.mode) {
            VibrationMode.NONE -> null
            VibrationMode.COUNT -> VibrationEffect.createWaveform(pulseTimings(settings.vibrationCount), NO_REPEAT)
            VibrationMode.CONTINUOUS -> if (forceCount) {
                VibrationEffect.createWaveform(pulseTimings(settings.vibrationCount), NO_REPEAT)
            } else {
                VibrationEffect.createWaveform(longArrayOf(0, PULSE_ON_MS, PULSE_OFF_MS), 0)
            }
        }
        if (effect != null) vibrate(effect)
        if (settings.sound) playSound()
        // Keeps the CPU awake so the auto-stop in finite mode and the looping sound run on time.
        val timeout = if (continuous) {
            CONTINUOUS_WAKE_LOCK_MS
        } else {
            durationMs(settings.vibrationCount) + WAKE_LOCK_SLACK_MS
        }
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntervalTimer:alert").apply {
            setReferenceCounted(false)
            acquire(timeout)
        }
    }

    /** Lets the user feel the pulse pattern from the settings screen. */
    fun preview(mode: VibrationMode = VibrationMode.COUNT) {
        if (isActive || mode == VibrationMode.NONE) return
        vibrate(VibrationEffect.createWaveform(pulseTimings(PREVIEW_PULSES), NO_REPEAT))
    }

    fun stop() {
        if (isActive) {
            vibrator.cancel()
            ringtone?.stop()
            ringtone = null
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
            isActive = false
        }
        // ON_AFTER_RELEASE: the screen then stays on for the normal timeout instead of going dark at once.
        screenLock?.takeIf { it.isHeld }?.release()
        screenLock = null
    }

    /**
     * Lights the screen when time is up. This does not depend on the full-screen-intent permission
     * or vendor "show on lock screen" switches, which can stop AlarmActivity from appearing; when
     * AlarmActivity does appear it keeps the screen on by itself.
     */
    private fun wakeScreen() {
        @Suppress("DEPRECATION") // No replacement for lighting the screen without an activity.
        val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE
        screenLock = powerManager.newWakeLock(flags, "IntervalTimer:screen").apply {
            setReferenceCounted(false)
            acquire(SCREEN_ON_MS)
        }
    }

    private fun vibrate(effect: VibrationEffect) {
        if (!vibrator.hasVibrator()) return
        // Alarm usage keeps the vibration working while the app is in the background.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, alarmAudioAttributes())
        }
    }

    private fun playSound() {
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: return
        ringtone = RingtoneManager.getRingtone(context, uri)?.apply {
            audioAttributes = alarmAudioAttributes()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLooping = true
            play()
        }
    }

    private fun alarmAudioAttributes() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    companion object {
        const val PULSE_ON_MS = 500L
        const val PULSE_OFF_MS = 500L
        private const val NO_REPEAT = -1
        private const val PREVIEW_PULSES = 3
        private const val WAKE_LOCK_SLACK_MS = 5_000L
        private const val CONTINUOUS_WAKE_LOCK_MS = 30 * 60_000L
        private const val SCREEN_ON_MS = 60_000L

        /** How long [pulses] vibration pulses take; COUNT mode silences itself after this. */
        fun durationMs(pulses: Int): Long = pulses * (PULSE_ON_MS + PULSE_OFF_MS)

        private fun pulseTimings(pulses: Int): LongArray =
            LongArray(1 + pulses * 2) { i -> if (i == 0) 0 else if (i % 2 == 1) PULSE_ON_MS else PULSE_OFF_MS }
    }
}
