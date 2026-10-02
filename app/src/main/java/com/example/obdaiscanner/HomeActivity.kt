package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** Главное меню — отдельные экраны функций. */
class HomeActivity : AppCompatActivity() {

    private lateinit var txtElm: TextView
    private lateinit var txtEcu: TextView

    private data class Tile(val title: String, val iconRes: Int, val action: () -> Unit)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        supportActionBar?.hide()

        txtElm = findViewById(R.id.txtElmStatus)
        txtEcu = findViewById(R.id.txtEcuStatus)
        ObdSession.ensureManager()
        WorkLog.init(this)
        DebugLog.enabled = true

        val grid = findViewById<GridLayout>(R.id.gridMenu)
        val tiles = listOf(
            Tile("Подключение", android.R.drawable.ic_menu_share) {
                startActivity(Intent(this, ConnectActivity::class.java))
            },
            Tile("Демо", android.R.drawable.ic_menu_slideshow) {
                startActivity(Intent(this, ConnectActivity::class.java).putExtra(ConnectActivity.EXTRA_DEMO, true))
            },
            Tile("Все датчики", android.R.drawable.ic_menu_agenda) {
                startActivity(Intent(this, SensorsActivity::class.java))
            },
            Tile("График", android.R.drawable.ic_menu_gallery) {
                startActivity(Intent(this, ChartActivity::class.java))
            },
            Tile("Ошибки (DTC)", android.R.drawable.ic_menu_info_details) {
                startActivity(Intent(this, DtcActivity::class.java))
            },
            Tile("AI / диагностика", android.R.drawable.ic_menu_edit) {
                startActivity(Intent(this, AiActivity::class.java))
            },
            Tile("Лог работы", android.R.drawable.ic_menu_sort_by_size) {
                startActivity(Intent(this, WorkLogActivity::class.java))
            },
            Tile("Debug-лог", android.R.drawable.ic_menu_recent_history) {
                startActivity(Intent(this, DebugLogActivity::class.java))
            },
            Tile("Настройки", android.R.drawable.ic_menu_preferences) {
                startActivity(Intent(this, SettingsActivity::class.java))
            },
            Tile("О приложении", android.R.drawable.ic_menu_help) {
                AppGuide.showAboutDialog(this)
            }
        )

        tiles.forEach { tile ->
            val cell = layoutInflater.inflate(R.layout.item_home_tile, grid, false)
            cell.findViewById<ImageView>(R.id.imgIcon).setImageResource(tile.iconRes)
            cell.findViewById<TextView>(R.id.txtLabel).text = tile.title
            cell.setOnClickListener { tile.action() }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setGravity(Gravity.FILL)
            }
            grid.addView(cell, lp)
        }

        findViewById<android.widget.Button>(R.id.btnDisconnect).setOnClickListener {
            ObdSession.disconnect()
            refreshStatus()
            Toast.makeText(this, "Отключено", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val elmOk = ObdSession.elmConnected
        val color = if (elmOk) 0xFF4CAF50.toInt() else 0xFFFF5252.toInt()
        txtElm.text = "Подключение к ELM: ${if (elmOk) "Подключено (${ObdSession.connLabel})" else "Нет"}"
        txtElm.setTextColor(color)
        txtEcu.text = "Подключение к ЭБУ: ${if (elmOk) ObdSession.ecuLabel else "Нет"}"
        txtEcu.setTextColor(color)
    }
}
