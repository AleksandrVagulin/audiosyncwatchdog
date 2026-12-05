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

class AudioWatchdogService : NotificationListenerService() {

    companion object {
        private const val TAG = "AudioWatchdog"
        const val PREFS_NAME = "watchdog_prefs"
        const val KEY_SERVICE_ENABLED = "service_enabled"

        const val KEY_TRUEHD_MIN = "truehd_min"
        const val KEY_TRUEHD_STEP = "truehd_step"
        const val KEY_DTSX_MIN = "dtsx_min"
        const val KEY_DTSX_STEP = "dtsx_step"
        const val KEY_DTSHD_MIN = "dtshd_min"
        const val KEY_DTSHD_STEP = "dtshd_step"

        const val DEFAULT_TRUEHD_MIN = 50
        const val DEFAULT_TRUEHD_STEP = 50L
        const val DEFAULT_DTSX_MIN = 35
        const val DEFAULT_DTSX_STEP = 50L
        const val DEFAULT_DTSHD_MIN = 35
        const val DEFAULT_DTSHD_STEP = 50L

        private const val TICK_INTERVAL_MS = 10_000L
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

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        attachToArloesController(controllers)
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val playingNow = state?.state == PlaybackState.STATE_PLAYING
            if (playingNow && !isPlaying) {
                isPlaying = true
                lastTickTimeMs = SystemClock.elapsedRealtime()
                scheduleSingleCodecDetection()
            } else if (!playingNow && isPlaying) {
                isPlaying = false
                continuousPlayTimeMs = 0L
                currentCodec = null
                Log.d(TAG, "Пауза или стоп. Таймер сброшен.")
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            // Сменился фильм или серия — сбрасываем таймер и кэш DTS для нового файла
            continuousPlayTimeMs = 0L
            currentCodec = null
            lastKnownDtsType = null
            if (isPlaying) {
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
        Log.i(TAG, ">>> Watchdog connected (Event-driven, Zero-Drop mode)!")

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
        sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        arloesController?.unregisterCallback(controllerCallback)
        arloesController = null
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(timerRunnable)
        bgExecutor.shutdownNow()
    }

    private fun attachToArloesController(controllers: List<MediaController>?) {
        val target = controllers?.firstOrNull { it.packageName == TARGET_PACKAGE }
        if (target?.sessionToken == arloesController?.sessionToken) return

        arloesController?.unregisterCallback(controllerCallback)
        arloesController = target

        if (target != null) {
            target.registerCallback(controllerCallback, mainHandler)
            val playingNow = target.playbackState?.state == PlaybackState.STATE_PLAYING
            isPlaying = playingNow
            continuousPlayTimeMs = 0L
            currentCodec = null
            lastKnownDtsType = null
            if (playingNow) {
                lastTickTimeMs = SystemClock.elapsedRealtime()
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

        bgExecutor.execute {
            val detected = detectCodecOnceViaShizuku()
            currentCodec = detected
            Log.i(TAG, ">>> Кодек определен при старте: ${detected?.label ?: "Обычный звук (игнор)"}")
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
        Log.i(TAG, ">>> TRIGGER SEEK (-${stepMs}ms) on${controller.packageName}: $currentPos ->$targetPos ms")
        controller.transportControls.seekTo(targetPos)
    }
}