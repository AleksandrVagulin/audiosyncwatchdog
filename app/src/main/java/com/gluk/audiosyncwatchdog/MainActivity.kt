package com.gluk.audiosyncwatchdog

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var btnToggleService: Button

    private lateinit var editTrueHdMin: EditText
    private lateinit var editTrueHdStep: EditText
    private lateinit var editDtsXMin: EditText
    private lateinit var editDtsXStep: EditText
    private lateinit var editDtsHdMin: EditText
    private lateinit var editDtsHdStep: EditText

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        updateStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(permissionListener)

        val prefs = getSharedPreferences(AudioWatchdogService.PREFS_NAME, Context.MODE_PRIVATE)

        val scrollView = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 40, 60, 40)
        }

        statusText = TextView(this).apply {
            textSize = 16f
            setPadding(0, 0, 0, 20)
        }

        btnToggleService = Button(this).apply {
            textSize = 17f
            setOnClickListener {
                val current = prefs.getBoolean(AudioWatchdogService.KEY_SERVICE_ENABLED, true)
                prefs.edit().putBoolean(AudioWatchdogService.KEY_SERVICE_ENABLED, !current).apply()
                updateStatus()
            }
        }

        layout.addView(statusText)
        layout.addView(btnToggleService)

        editTrueHdMin = createNumberInput(prefs.getInt(AudioWatchdogService.KEY_TRUEHD_MIN, AudioWatchdogService.DEFAULT_TRUEHD_MIN).toString())
        editTrueHdStep = createNumberInput(prefs.getLong(AudioWatchdogService.KEY_TRUEHD_STEP, AudioWatchdogService.DEFAULT_TRUEHD_STEP).toString())
        layout.addView(createRuleRow("Dolby TrueHD:", editTrueHdMin, editTrueHdStep))

        editDtsXMin = createNumberInput(prefs.getInt(AudioWatchdogService.KEY_DTSX_MIN, AudioWatchdogService.DEFAULT_DTSX_MIN).toString())
        editDtsXStep = createNumberInput(prefs.getLong(AudioWatchdogService.KEY_DTSX_STEP, AudioWatchdogService.DEFAULT_DTSX_STEP).toString())
        layout.addView(createRuleRow("DTS:X:", editDtsXMin, editDtsXStep))

        editDtsHdMin = createNumberInput(prefs.getInt(AudioWatchdogService.KEY_DTSHD_MIN, AudioWatchdogService.DEFAULT_DTSHD_MIN).toString())
        editDtsHdStep = createNumberInput(prefs.getLong(AudioWatchdogService.KEY_DTSHD_STEP, AudioWatchdogService.DEFAULT_DTSHD_STEP).toString())
        layout.addView(createRuleRow("DTS-HD MA:", editDtsHdMin, editDtsHdStep))

        val btnSave = Button(this).apply {
            text = "Сохранить интервалы и шаги"
            textSize = 16f
            setOnClickListener {
                val thMin = editTrueHdMin.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: AudioWatchdogService.DEFAULT_TRUEHD_MIN
                val thStep = editTrueHdStep.text.toString().toLongOrNull()?.coerceAtLeast(10L) ?: AudioWatchdogService.DEFAULT_TRUEHD_STEP

                val dxMin = editDtsXMin.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: AudioWatchdogService.DEFAULT_DTSX_MIN
                val dxStep = editDtsXStep.text.toString().toLongOrNull()?.coerceAtLeast(10L) ?: AudioWatchdogService.DEFAULT_DTSX_STEP

                val dhMin = editDtsHdMin.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: AudioWatchdogService.DEFAULT_DTSHD_MIN
                val dhStep = editDtsHdStep.text.toString().toLongOrNull()?.coerceAtLeast(10L) ?: AudioWatchdogService.DEFAULT_DTSHD_STEP

                prefs.edit()
                    .putInt(AudioWatchdogService.KEY_TRUEHD_MIN, thMin)
                    .putLong(AudioWatchdogService.KEY_TRUEHD_STEP, thStep)
                    .putInt(AudioWatchdogService.KEY_DTSX_MIN, dxMin)
                    .putLong(AudioWatchdogService.KEY_DTSX_STEP, dxStep)
                    .putInt(AudioWatchdogService.KEY_DTSHD_MIN, dhMin)
                    .putLong(AudioWatchdogService.KEY_DTSHD_STEP, dhStep)
                    .apply()

                Toast.makeText(this@MainActivity, "Настройки сохранены!", Toast.LENGTH_SHORT).show()
                updateStatus()
            }
        }

        val btnShizuku = Button(this).apply {
            text = "Запросить доступ Shizuku"
            setOnClickListener {
                if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    Shizuku.requestPermission(1001)
                }
                updateStatus()
            }
        }

        val btnNotif = Button(this).apply {
            text = "Открыть доступ к уведомлениям"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }

        layout.addView(btnSave)
        layout.addView(btnShizuku)
        layout.addView(btnNotif)

        scrollView.addView(layout)
        setContentView(scrollView)

        btnToggleService.requestFocus()
        updateStatus()
    }

    private fun createNumberInput(initialValue: String): EditText {
        return EditText(this).apply {
            setText(initialValue)
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 16f
            minWidth = 140
        }
    }

    private fun createRuleRow(label: String, minInput: EditText, stepInput: EditText): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 12)

            val title = TextView(this@MainActivity).apply {
                text = "$label  Интервал (мин): "
                textSize = 16f
            }
            val stepLabel = TextView(this@MainActivity).apply {
                text = "   Шаг (мс): "
                textSize = 16f
            }

            addView(title)
            addView(minInput)
            addView(stepLabel)
            addView(stepInput)
        }
    }

    private fun updateStatus() {
        val prefs = getSharedPreferences(AudioWatchdogService.PREFS_NAME, Context.MODE_PRIVATE)
        val isEnabled = prefs.getBoolean(AudioWatchdogService.KEY_SERVICE_ENABLED, true)

        val shizukuRunning = Shizuku.pingBinder()
        val hasPerm = shizukuRunning && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

        if (isEnabled) {
            btnToggleService.text = "● СЕРВИС ВКЛЮЧЕН (Нажми для отключения)"
            btnToggleService.setTextColor(Color.parseColor("#2E7D32"))
        } else {
            btnToggleService.text = "○ СЕРВИС ВЫКЛЮЧЕН (Нажми для включения)"
            btnToggleService.setTextColor(Color.parseColor("#C62828"))
        }

        statusText.text = "AudioSync Watchdog (Только Arloes)\n" +
                "• Состояние: ${if (isEnabled) "АКТИВЕН" else "НА ПАУЗЕ"}  |  " +
                "Shizuku: ${if (shizukuRunning && hasPerm) "ОК" else "ТРЕБУЕТ ЗАПУСКА/ПРАВ"}"
    }

    override fun onDestroy() {
        super.onDestroy()
        Shizuku.removeRequestPermissionResultListener(permissionListener)
    }
}