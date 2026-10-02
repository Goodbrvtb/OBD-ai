package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/** Старый монолитный экран: перенаправляет в главное меню. */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        finish()
    }
}
