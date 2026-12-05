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
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var btnToggleService: Button
    private lateinit var modeRadioGroup: RadioGroup
    private lateinit var radioModeTimer: RadioButton
    private lateinit var radioModeAutoStall: RadioButton

    private lateinit var editTrueHdMin: EditText
    private lateinit var editTrueHdStep: EditText
    private lateinit var editDtsXMin: EditText
    private lateinit var editDtsXStep: EditText
    private lateinit var editDtsHdMin: EditText
    private lateinit var editDtsHdStep: EditText
    private lateinit var editAutoStep: EditText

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

        // Переключатель режимов работы
        val modeTitle = TextView(this).apply {
            text = "\nРежим срабатывания:"
            textSize = 17f
            setPadding(0, 12, 0, 8)
        }
        layout.addView(modeTitle)

        radioModeTimer = RadioButton(this).apply {
            id = 101
            text = "Режим 1: По заданным интервалам (превентивный, нужен Shizuku)"
            textSize = 15f
        }

        radioModeAutoStall = RadioButton(this).apply {
            id = 102
            text = "Режим 2: Автомат при затыке буфера (STATE_BUFFERING, без Shizuku)"
            textSize = 15f
        }

        modeRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(radioModeTimer)
            addView(radioModeAutoStall)

            val savedMode = prefs.getInt(AudioWatchdogService.KEY_WORK_MODE, AudioWatchdogService.MODE_TIMER)
            check(if (savedMode == AudioWatchdogService.MODE_AUTO_STALL) 102 else 101)

            setOnCheckedChangeListener { _, checkedId ->
                val selectedMode = if (checkedId == 102) {
                    AudioWatchdogService.MODE_AUTO_STALL
                } else {
                    AudioWatchdogService.MODE_TIMER
                }
                prefs.edit().putInt(AudioWatchdogService.KEY_WORK_MODE, selectedMode).apply()
                updateStatus()
            }
        }
        layout.addView(modeRadioGroup)

        // Настройки Режима 1
        val timerHeader = TextView(this).apply {
            text = "\nНастройки Режима 1 (По таймеру):"
            textSize = 16f
            setPadding(0, 12, 0, 4)
        }
        layout.addView(timerHeader)

        editTrueHdMin = createNumberInput(prefs.getInt(AudioWatchdogService.KEY_TRUEHD_MIN, AudioWatchdogService.DEFAULT_TRUEHD_MIN).toString())
        editTrueHdStep = createNumberInput(prefs.getLong(AudioWatchdogService.KEY_TRUEHD_STEP, AudioWatchdogService.DEFAULT_TRUEHD_STEP).toString())
        layout.addView(createRuleRow("Dolby TrueHD:", editTrueHdMin, editTrueHdStep))

        editDtsXMin = createNumberInput(prefs.getInt(AudioWatchdogService.KEY_DTSX_MIN, AudioWatchdogService.DEFAULT_DTSX_MIN).toString())
        editDtsXStep = createNumberInput(prefs.getLong(AudioWatchdogService.KEY_DTSX_STEP, AudioWatchdogService.DEFAULT_DTSX_STEP).toString())
        layout.addView(createRuleRow("DTS:X:", editDtsXMin, editDtsXStep))

        editDtsHdMin = createNumberInput(prefs.getInt(AudioWatchdogService.KEY_DTSHD_MIN, AudioWatchdogService.DEFAULT_DTSHD_MIN).toString())
        editDtsHdStep = createNumberInput(prefs.getLong(AudioWatchdogService.KEY_DTSHD_STEP, AudioWatchdogService.DEFAULT_DTSHD_STEP).toString())
        layout.addView(createRuleRow("DTS-HD MA:", editDtsHdMin, editDtsHdStep))

        // Настройки Режима 2
        val autoHeader = TextView(this).apply {
            text = "\nНастройки Режима 2 (Автомат при затыке буфера):"
            textSize = 16f
            setPadding(0, 12, 0, 4)
        }
        layout.addView(autoHeader)

        editAutoStep = createNumberInput(prefs.getLong(AudioWatchdogService.KEY_AUTO_STEP, AudioWatchdogService.DEFAULT_AUTO_STEP).toString())
        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 16)
            addView(TextView(this@MainActivity).apply {
                text = "Шаг отката при зависании (мс): "
                textSize = 16f
            })
            addView(editAutoStep)
        }
        layout.addView(autoRow)

        val btnSave = Button(this).apply {
            text = "Сохранить настройки"
            textSize = 16f
            setOnClickListener {
                val thMin = editTrueHdMin.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: AudioWatchdogService.DEFAULT_TRUEHD_MIN
                val thStep = editTrueHdStep.text.toString().toLongOrNull()?.coerceAtLeast(10L) ?: AudioWatchdogService.DEFAULT_TRUEHD_STEP

                val dxMin = editDtsXMin.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: AudioWatchdogService.DEFAULT_DTSX_MIN
                val dxStep = editDtsXStep.text.toString().toLongOrNull()?.coerceAtLeast(10L) ?: AudioWatchdogService.DEFAULT_DTSX_STEP

                val dhMin = editDtsHdMin.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: AudioWatchdogService.DEFAULT_DTSHD_MIN
                val dhStep = editDtsHdStep.text.toString().toLongOrNull()?.coerceAtLeast(10L) ?: AudioWatchdogService.DEFAULT_DTSHD_STEP

                val autoStep = editAutoStep.text.toString().toLongOrNull()?.coerceAtLeast(10L) ?: AudioWatchdogService.DEFAULT_AUTO_STEP

                prefs.edit()
                    .putInt(AudioWatchdogService.KEY_TRUEHD_MIN, thMin)
                    .putLong(AudioWatchdogService.KEY_TRUEHD_STEP, thStep)
                    .putInt(AudioWatchdogService.KEY_DTSX_MIN, dxMin)
                    .putLong(AudioWatchdogService.KEY_DTSX_STEP, dxStep)
                    .putInt(AudioWatchdogService.KEY_DTSHD_MIN, dhMin)
                    .putLong(AudioWatchdogService.KEY_DTSHD_STEP, dhStep)
                    .putLong(AudioWatchdogService.KEY_AUTO_STEP, autoStep)
                    .apply()

                Toast.makeText(this@MainActivity, "Настройки сохранены!", Toast.LENGTH_SHORT).show()
                updateStatus()
            }
        }

        val btnShizuku = Button(this).apply {
            text = "Запросить доступ Shizuku (для Режима 1)"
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
            setPadding(0, 8, 0, 8)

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
        val mode = prefs.getInt(AudioWatchdogService.KEY_WORK_MODE, AudioWatchdogService.MODE_TIMER)

        val shizukuRunning = Shizuku.pingBinder()
        val hasPerm = shizukuRunning && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

        if (isEnabled) {
            btnToggleService.text = "● СЕРВИС ВКЛЮЧЕН (Нажми для отключения)"
            btnToggleService.setTextColor(Color.parseColor("#2E7D32"))
        } else {
            btnToggleService.text = "○ СЕРВИС ВЫКЛЮЧЕН (Нажми для включения)"
            btnToggleService.setTextColor(Color.parseColor("#C62828"))
        }

        val modeLabel = if (mode == AudioWatchdogService.MODE_AUTO_STALL) {
            "Автомат (по затыку буфера)"
        } else {
            "По таймеру"
        }

        val shizukuStatus = if (mode == AudioWatchdogService.MODE_AUTO_STALL) {
            "Не требуется"
        } else if (shizukuRunning && hasPerm) {
            "ОК"
        } else {
            "ТРЕБУЕТ ЗАПУСКА/ПРАВ"
        }

        statusText.text = "AudioSync Watchdog (Arloes)\n" +
                "• Сервис: ${if (isEnabled) "АКТИВЕН" else "НА ПАУЗЕ"}  |  Режим: $modeLabel\n" +
                "• Shizuku: $shizukuStatus"
    }

    override fun onDestroy() {
        super.onDestroy()
        Shizuku.removeRequestPermissionResultListener(permissionListener)
    }
}