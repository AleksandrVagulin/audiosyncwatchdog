package com.gluk.audiosyncwatchdog

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.util.concurrent.Executors
import kotlin.math.abs

class AudioWatchdogService : NotificationListenerService() {

    companion object {
        private const val TAG = "AudioWatchdog"
        const val PREFS_NAME = "watchdog_prefs"
        const val KEY_SERVICE_ENABLED = "service_enabled"

        // Режимы работы
        const val KEY_WORK_MODE = "work_mode"
        const val MODE_TIMER = 0       // Превентивный по таймеру
        const val MODE_AUTO_STALL = 1  // Реактивный при зависании буфера (STATE_BUFFERING)

        // Настройки для Режима 1 (Таймер)
        const val KEY_TRUEHD_MIN = "truehd_min"
        const val KEY_TRUEHD_STEP = "truehd_step"
        const val KEY_DTSX_MIN = "dtsx_min"
        const val KEY_DTSX_STEP = "dtsx_step"
        const val KEY_DTSHD_MIN = "dtshd_min"
        const val KEY_DTSHD_STEP = "dtshd_step"

        // Настройки для Режима 2 (Автомат по буферу)
        const val KEY_AUTO_STEP = "auto_step"

        const val DEFAULT_TRUEHD_MIN = 50
        const val DEFAULT_TRUEHD_STEP = 50L
        const val DEFAULT_DTSX_MIN = 35
        const val DEFAULT_DTSX_STEP = 50L
        const val DEFAULT_DTSHD_MIN = 35
        const val DEFAULT_DTSHD_STEP = 50L
        const val DEFAULT_AUTO_STEP = 50L

        private const val TICK_INTERVAL_MS = 10_000L
        private const val STALL_CONFIRM_DELAY_MS = 100L      // Ждем 1.2 сек, чтобы отсечь микролаг сети
        private const val STARTUP_GRACE_PERIOD_MS = 10_000L    // Игнорируем буферизацию в первые 10 сек старта/перемотки
        private const val SEEK_COOLDOWN_MS = 30_000L           // Защита от зацикливания (не чаще раза в 30 сек)

        private const val TARGET_PACKAGE = "tv.arloes.app"
    }

    private enum class HdCodecType(val label: String) {
        TRUEHD("Dolby TrueHD"),
        DTSX("DTS:X"),
        DTSHD("DTS-HD MA")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var sessionManager: MediaSessionManager? = null
    private var arloesController: MediaController? = null

    @Volatile
    private var currentCodec: HdCodecType? = null

    @Volatile
    private var lastKnownDtsType: HdCodecType? = null

    private var isPlaying = false
    private var continuousPlayTimeMs = 0L
    private var lastTickTimeMs = 0L

    // Трекинг для Режима 2 (Автомат по STATE_BUFFERING)
    private var lastStablePlayStartMs = 0L
    private var lastWatchdogSeekMs = 0L
    private var lastKnownPosMs = 0L
    private var lastPosUpdateRealtimeMs = 0L

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        attachToArloesController(controllers)
    }

    private val stallCheckRunnable = Runnable {
        val controller = arloesController ?: return@Runnable
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SERVICE_ENABLED, true)) return@Runnable
        if (prefs.getInt(KEY_WORK_MODE, MODE_TIMER) != MODE_AUTO_STALL) return@Runnable

        // Проверяем, что плеер спустя 1.2 сек всё ещё висит в STATE_BUFFERING
        if (controller.playbackState?.state == PlaybackState.STATE_BUFFERING) {
            val stepMs = prefs.getLong(KEY_AUTO_STEP, DEFAULT_AUTO_STEP)
            val now = SystemClock.elapsedRealtime()
            lastWatchdogSeekMs = now
            lastStablePlayStartMs = now
            Log.i(TAG, ">>> [AUTO-STALL] Зафиксировано зависание буфера (STATE_BUFFERING > 1.2s)!")
            performMicroSeek(controller, stepMs)
        }
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (state == null) return
            val now = SystemClock.elapsedRealtime()
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val mode = prefs.getInt(KEY_WORK_MODE, MODE_TIMER)

            // Детект ручной перемотки по таймлайну (скачок позиции более чем на 2.5 сек)
            val isManualSeek = if (lastPosUpdateRealtimeMs > 0 && isPlaying) {
                val expectedPos = lastKnownPosMs + (now - lastPosUpdateRealtimeMs)
                abs(state.position - expectedPos) > 2_500L
            } else {
                false
            }

            if (isManualSeek) {
                lastStablePlayStartMs = now
                mainHandler.removeCallbacks(stallCheckRunnable)
            }

            lastKnownPosMs = state.position
            lastPosUpdateRealtimeMs = now

            when (state.state) {
                PlaybackState.STATE_PLAYING -> {
                    mainHandler.removeCallbacks(stallCheckRunnable)
                    if (!isPlaying) {
                        isPlaying = true
                        lastTickTimeMs = now
                        lastStablePlayStartMs = now
                        if (mode == MODE_TIMER) {
                            scheduleSingleCodecDetection()
                        } else {
                            Log.d(TAG, "[AUTO-STALL] Воспроизведение активно, слежу за буфером...")
                        }
                    }
                }

                PlaybackState.STATE_BUFFERING -> {
                    // Если плеер перешел в BUFFERING прямо из активного воспроизведения (а не с паузы)
                    if (isPlaying && mode == MODE_AUTO_STALL && !isManualSeek) {
                        val playedLongEnough = (now - lastStablePlayStartMs) >= STARTUP_GRACE_PERIOD_MS
                        val cooldownPassed = (now - lastWatchdogSeekMs) >= SEEK_COOLDOWN_MS

                        if (playedLongEnough && cooldownPassed) {
                            mainHandler.removeCallbacks(stallCheckRunnable)
                            mainHandler.postDelayed(stallCheckRunnable, STALL_CONFIRM_DELAY_MS)
                            Log.d(TAG, "[AUTO-STALL] Обнаружен STATE_BUFFERING, жду ${STALL_CONFIRM_DELAY_MS}мс для подтверждения...")
                        }
                    }
                }

                else -> {
                    // STATE_PAUSED, STATE_STOPPED и т.д.
                    mainHandler.removeCallbacks(stallCheckRunnable)
                    if (isPlaying) {
                        isPlaying = false
                        continuousPlayTimeMs = 0L
                        currentCodec = null
                        Log.d(TAG, "Пауза или стоп. Состояние сброшено.")
                    }
                }
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val now = SystemClock.elapsedRealtime()
            mainHandler.removeCallbacks(stallCheckRunnable)
            continuousPlayTimeMs = 0L
            currentCodec = null
            lastKnownDtsType = null
            lastStablePlayStartMs = now
            lastPosUpdateRealtimeMs = 0L

            val mode = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_WORK_MODE, MODE_TIMER)
            if (isPlaying && mode == MODE_TIMER) {
                scheduleSingleCodecDetection()
            }
        }
    }

    private val timerRunnable = object : Runnable {
        override fun run() {
            onTimerTick()
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, ">>> Watchdog connected (Dual-Mode: Timer + Auto-Stall)!")

        sessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val componentName = ComponentName(this, AudioWatchdogService::class.java)

        try {
            sessionManager?.addOnActiveSessionsChangedListener(sessionsListener, componentName)
            attachToArloesController(sessionManager?.getActiveSessions(componentName))
        } catch (e: SecurityException) {
            Log.e(TAG, "Нет прав NotificationListener", e)
        }

        lastTickTimeMs = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(timerRunnable)
        mainHandler.post(timerRunnable)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        mainHandler.removeCallbacks(timerRunnable)
        mainHandler.removeCallbacks(stallCheckRunnable)
        sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        arloesController?.unregisterCallback(controllerCallback)
        arloesController = null
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(timerRunnable)
        mainHandler.removeCallbacks(stallCheckRunnable)
        bgExecutor.shutdownNow()
    }

    private fun attachToArloesController(controllers: List<MediaController>?) {
        val target = controllers?.firstOrNull { it.packageName == TARGET_PACKAGE }
        if (target?.sessionToken == arloesController?.sessionToken) return

        mainHandler.removeCallbacks(stallCheckRunnable)
        arloesController?.unregisterCallback(controllerCallback)
        arloesController = target

        if (target != null) {
            target.registerCallback(controllerCallback, mainHandler)
            val now = SystemClock.elapsedRealtime()
            val playingNow = target.playbackState?.state == PlaybackState.STATE_PLAYING
            isPlaying = playingNow
            continuousPlayTimeMs = 0L
            currentCodec = null
            lastKnownDtsType = null
            lastStablePlayStartMs = now
            lastPosUpdateRealtimeMs = now
            lastKnownPosMs = target.playbackState?.position ?: 0L

            val mode = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_WORK_MODE, MODE_TIMER)
            if (playingNow && mode == MODE_TIMER) {
                lastTickTimeMs = now
                scheduleSingleCodecDetection()
            }
        } else {
            isPlaying = false
            continuousPlayTimeMs = 0L
            currentCodec = null
            lastKnownDtsType = null
        }
    }

    private fun scheduleSingleCodecDetection() {
        mainHandler.removeCallbacks(detectRunnable)
        mainHandler.postDelayed(detectRunnable, 1500L)
    }

    private val detectRunnable = Runnable {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SERVICE_ENABLED, true) || !isPlaying) return@Runnable
        if (prefs.getInt(KEY_WORK_MODE, MODE_TIMER) != MODE_TIMER) return@Runnable

        bgExecutor.execute {
            val detected = detectCodecOnceViaShizuku()
            currentCodec = detected
            Log.i(TAG, ">>> [TIMER] Кодек определен при старте: ${detected?.label ?: "Обычный звук (игнор)"}")
        }
    }

    private fun onTimerTick() {
        val now = SystemClock.elapsedRealtime()
        val delta = if (lastTickTimeMs > 0) now - lastTickTimeMs else TICK_INTERVAL_MS
        lastTickTimeMs = now

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SERVICE_ENABLED, true)) {
            continuousPlayTimeMs = 0L
            return
        }

        // В Режиме 2 таймер не используется
        if (prefs.getInt(KEY_WORK_MODE, MODE_TIMER) != MODE_TIMER) {
            continuousPlayTimeMs = 0L
            return
        }

        val controller = arloesController ?: return
        val codec = currentCodec ?: return
        if (!isPlaying) return

        continuousPlayTimeMs += delta

        val (intervalMin, stepMs) = when (codec) {
            HdCodecType.TRUEHD -> Pair(
                prefs.getInt(KEY_TRUEHD_MIN, DEFAULT_TRUEHD_MIN),
                prefs.getLong(KEY_TRUEHD_STEP, DEFAULT_TRUEHD_STEP)
            )
            HdCodecType.DTSX -> Pair(
                prefs.getInt(KEY_DTSX_MIN, DEFAULT_DTSX_MIN),
                prefs.getLong(KEY_DTSX_STEP, DEFAULT_DTSX_STEP)
            )
            HdCodecType.DTSHD -> Pair(
                prefs.getInt(KEY_DTSHD_MIN, DEFAULT_DTSHD_MIN),
                prefs.getLong(KEY_DTSHD_STEP, DEFAULT_DTSHD_STEP)
            )
        }

        val limitMs = intervalMin * 60 * 1000L

        Log.d(
            TAG,
            "Playing [Arloes] | Audio: ${codec.label} (${intervalMin}m / -${stepMs}ms) | " +
                    "Timer: ${continuousPlayTimeMs / 1000}s / ${limitMs / 1000}s"
        )

        if (continuousPlayTimeMs >= limitMs) {
            performMicroSeek(controller, stepMs)
            continuousPlayTimeMs = 0L
        }
    }

    private fun runShizukuCommand(cmd: Array<String>): String {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply { isAccessible = true }

        val process = method.invoke(null, cmd, null, null) as ShizukuRemoteProcess
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        return output
    }

    private fun detectCodecOnceViaShizuku(): HdCodecType? {
        if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            return null
        }

        return try {
            val flingerOutput = runShizukuCommand(
                arrayOf("sh", "-c", "dumpsys media.audio_flinger | grep -E 'Standby:|HAL format:'")
            )

            var isCurrentStreamActive = false
            var activeHalFormat: String? = null

            for (line in flingerOutput.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("Standby:")) {
                    isCurrentStreamActive = trimmed.equals("Standby: no", ignoreCase = true)
                } else if (isCurrentStreamActive && trimmed.startsWith("HAL format:")) {
                    activeHalFormat = trimmed.uppercase()
                    break
                }
            }

            if (activeHalFormat == null) return null

            when {
                "DOLBY_TRUEHD" in activeHalFormat -> HdCodecType.TRUEHD
                "DTS" in activeHalFormat -> classifyDtsTrackFromArloesLog()
                else -> null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка Shizuku: ${e.message}")
            null
        }
    }

    private fun classifyDtsTrackFromArloesLog(): HdCodecType {
        lastKnownDtsType?.let { return it }

        return try {
            val output = runShizukuCommand(
                arrayOf("sh", "-c", "logcat -d --pid=\$(pidof $TARGET_PACKAGE) | grep 'audio/vnd.dts' | grep 'Format(' | tail -n 1")
            ).uppercase()

            val detected = if ("DTS:X" in output || "DTS-X" in output || "DTSX" in output) {
                HdCodecType.DTSX
            } else {
                HdCodecType.DTSHD
            }
            lastKnownDtsType = detected
            detected
        } catch (_: Exception) {
            HdCodecType.DTSHD
        }
    }

    private fun performMicroSeek(controller: MediaController, stepMs: Long) {
        val state = controller.playbackState ?: return
        val timeDiff = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
        val currentPos = state.position + (timeDiff * state.playbackSpeed).toLong()

        val targetPos = (currentPos - stepMs).coerceAtLeast(0L)
        Log.i(TAG, ">>> TRIGGER SEEK (-${stepMs}ms) on ${controller.packageName}: $currentPos -> $targetPos ms")
        controller.transportControls.seekTo(targetPos)
    }
}