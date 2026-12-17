package com.btcmonitor

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.content.pm.PackageManager

class SetupActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var rowsContainer: LinearLayout
    private val prefs by lazy { getSharedPreferences("btc_settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (prefs.getBoolean(KEY_SETUP_COMPLETE, false)) {
            openMain()
            return
        }
        buildScreen()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        if (::rowsContainer.isInitialized) refreshStatus()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        root.addView(TextView(this).apply {
            text = "BTC Monitor"
            textSize = 26f
            setTextColor(0xFFF7931A.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "Первоначальная настройка фоновой работы"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        })
        root.addView(TextView(this).apply {
            text = "Разрешения помогают получать уведомления и продолжать мониторинг, когда экран выключен или приложение свёрнуто. Android попросит подтвердить некоторые настройки отдельно."
            textSize = 14f
            setTextColor(0xFFCCCCCC.toInt())
            setPadding(0, 0, 0, dp(14))
        })

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(statusView)

        val scroll = ScrollView(this)
        rowsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(rowsContainer)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        addSettingRow("1. Уведомления",
            "Разрешить BTC Monitor показывать уведомления.",
            "Разрешить", { requestNotifications() })
        addSettingRow("2. Работа без ограничений батареи",
            "Помогает Android не останавливать приложение в фоне.",
            "Настроить", { requestBatteryExemption() })
        addSettingRow("3. Точные будильники",
            "Нужно для своевременного выполнения запланированных уведомлений.",
            "Настроить", { openExactAlarmSettings() })
        addSettingRow("4. Фоновые данные",
            "Проверьте, что мобильные данные и Wi-Fi разрешены в фоне, а экономия трафика не блокирует приложение.",
            "Открыть настройки приложения", { openAppDetails() })
        addSettingRow("5. Автозапуск на Samsung",
            "Убедитесь, что BTC Monitor не находится в спящих или глубоко спящих приложениях. Если доступен список приложений с разрешённым автозапуском, добавьте туда BTC Monitor.",
            "Инструкция", { showSamsungInstructions() })

        root.addView(Button(this).apply {
            text = "Завершить настройку и открыть BTC Monitor"
            textSize = 14f
            setOnClickListener {
                prefs.edit().putBoolean(KEY_SETUP_COMPLETE, true).apply()
                openMain()
            }
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        setContentView(root)
    }

    private fun addSettingRow(heading: String, details: String, buttonText: String, action: () -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(0xFF171717.toInt())
        }
        card.addView(TextView(this).apply {
            text = heading
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
        })
        card.addView(TextView(this).apply {
            text = details
            textSize = 13f
            setTextColor(0xFFBBBBBB.toInt())
            setPadding(0, dp(4), 0, dp(6))
        })
        card.addView(Button(this).apply {
            text = buttonText
            setOnClickListener { action() }
        })
        rowsContainer.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(9) })
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            Toast.makeText(this, "Разрешение на уведомления уже доступно", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Ограничения батареи уже отключены", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            openAppDetails()
        }
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        if (alarmManager.canScheduleExactAlarms()) {
            Toast.makeText(this, "Разрешение на точные будильники уже доступно", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            openAppDetails()
        }
    }

    private fun openAppDetails() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось открыть настройки приложения", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSamsungInstructions() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Настройки фоновой работы Samsung")
            .setMessage("Откройте «Батарея» → «Ограничения фонового использования». Убедитесь, что BTC Monitor не находится в спящих или глубоко спящих приложениях. Если доступен список приложений с разрешённым автозапуском, добавьте туда BTC Monitor. Названия пунктов зависят от версии One UI.")
            .setPositiveButton("Открыть настройки батареи") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    openAppDetails()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun refreshStatus() {
        val notificationsOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val batteryOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        val exactOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            (getSystemService(ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()

        statusView.text = "Состояние разрешений:\n" +
            "${mark(notificationsOk)} Уведомления\n" +
            "${mark(batteryOk)} Работа без ограничений батареи\n" +
            "${mark(exactOk)} Точные будильники\n" +
            "○ Фоновые данные и автозапуск — проверьте в настройках телефона"
    }

    private fun mark(ok: Boolean) = if (ok) "✓" else "○"
    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) refreshStatus()
    }

    companion object {
        private const val KEY_SETUP_COMPLETE = "first_run_setup_complete"
        private const val REQUEST_NOTIFICATIONS = 8401
    }
}
