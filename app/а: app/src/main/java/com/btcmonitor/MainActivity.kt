package com.btcmonitor

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.view.Gravity
import android.widget.*
import org.json.JSONObject
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var price: TextView
    private lateinit var change: TextView
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())

    private var interval = 5
    private var notificationsEnabled = true

    private val updateTask = object : Runnable {
        override fun run() {
            loadPrice()
            handler.postDelayed(this, interval * 60 * 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 30, 24, 30)
            setBackgroundColor(Color.rgb(15, 20, 30))
        }

        val title = TextView(this).apply {
            text = "₿ BTC MONITOR"
            textSize = 30f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        price = TextView(this).apply {
            text = "Загрузка курса..."
            textSize = 34f
            setTextColor(Color.rgb(255, 190, 50))
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 20)
        }

        change = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        status = TextView(this).apply {
            text = "Подключение..."
            textSize = 14f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 20)
        }

        val intervalTitle = TextView(this).apply {
            text = "Интервал обновления:"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val intervals = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            gravity = Gravity.CENTER
        }

        listOf(5, 15, 30, 60).forEach { minutes ->
            val radio = RadioButton(this).apply {
                text = "${minutes}м"
                textSize = 14f
                setTextColor(Color.WHITE)
                id = minutes
            }
            intervals.addView(radio)
        }

        intervals.check(5)

        intervals.setOnCheckedChangeListener { _, id ->
            interval = id
            handler.removeCallbacks(updateTask)
            handler.post(updateTask)
        }

        val notification = Switch(this).apply {
            text = "Уведомления"
            textSize = 18f
            setTextColor(Color.WHITE)
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                notificationsEnabled = checked
            }
        }

        val refresh = Button(this).apply {
            text = "ОБНОВИТЬ КУРС"
            setOnClickListener { loadPrice() }
        }

        layout.addView(title)
        layout.addView(price)
        layout.addView(change)
        layout.addView(status)
        layout.addView(intervalTitle)
        layout.addView(intervals)
        layout.addView(notification)
        layout.addView(refresh)

        setContentView(layout)
        loadPrice()
        handler.postDelayed(updateTask, interval * 60 * 1000L)
    }

    private fun loadPrice() {
        status.text = "Обновление данных..."

        thread {
            try {
                val response = URL(
                    "https://api.binance.com/api/v3/ticker/24hr?symbol=BTCUSDT"
                ).readText()

                val data = JSONObject(response)
                val currentPrice = data.getDouble("lastPrice")
                val percent = data.getDouble("priceChangePercent")

                runOnUiThread {
                    price.text = "$" + String.format("%.2f", currentPrice)
                    change.text = String.format(
                        "%+.2f%% за 24 часа", percent
                    )
                    change.setTextColor(
                        if (percent >= 0) Color.GREEN else Color.RED
                    )
                    status.text = "Последнее обновление: ${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())}"
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Ошибка подключения. Повторите попытку."
                }
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(updateTask)
        super.onDestroy()
    }
}
