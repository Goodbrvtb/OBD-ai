package com.example.obdaiscanner

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Базовый тёмный экран с заголовком и кнопкой «в меню». */
abstract class BaseScreenActivity : AppCompatActivity() {

    protected fun setupScreen(title: String, contentLayoutRes: Int): View {
        setContentView(R.layout.activity_screen_host)
        supportActionBar?.hide()
        findViewById<TextView>(R.id.txtScreenTitle).text = title
        findViewById<Button>(R.id.btnScreenHome).apply {
            contentDescription = getString(R.string.cd_home_menu)
            setOnClickListener { goHome() }
        }
        val host = findViewById<FrameLayout>(R.id.screenContent)
        return LayoutInflater.from(this).inflate(contentLayoutRes, host, true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ObdSession.ensureManager()
        DebugLog.enabled = true
    }
}
