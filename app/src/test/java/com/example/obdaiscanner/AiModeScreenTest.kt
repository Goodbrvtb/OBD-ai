package com.example.obdaiscanner

import android.app.Application
import android.content.Intent
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Экран AI открывается в режиме универсального контекста со своим отчётом. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AiModeScreenTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        DebugLog.enabled = false
        ObdSession.disconnect()
        ObdSession.universalSession = false
        ObdSession.setAiReport(AiMode.OBD, "отчёт OBD")
        ObdSession.setAiReport(AiMode.UNIVERSAL, "отчёт универсального режима")
    }

    @After
    fun tearDown() {
        ObdSession.disconnect()
    }

    @Test
    fun universalAiScreen_showsModeTitleAndOwnReport() {
        val intent = Intent(app, AiActivity::class.java)
            .putExtra(AiActivity.EXTRA_MODE, AiActivity.MODE_UNIVERSAL)
        val activity = Robolectric.buildActivity(AiActivity::class.java, intent).setup().get()
        try {
            val title = activity.findViewById<TextView>(R.id.txtScreenTitle).text.toString()
            assertThat(title).isEqualTo(AiMode.UNIVERSAL.title)
            val result = activity.findViewById<TextView>(R.id.txtAiResult).text.toString()
            assertThat(result).isEqualTo("отчёт универсального режима")
        } finally {
            activity.finish()
        }
    }

    @Test
    fun screenWithoutExtra_usesActiveSessionMode() {
        ObdSession.universalSession = true
        val activity = Robolectric.buildActivity(AiActivity::class.java).setup().get()
        try {
            val title = activity.findViewById<TextView>(R.id.txtScreenTitle).text.toString()
            assertThat(title).isEqualTo(AiMode.UNIVERSAL.title)
            val result = activity.findViewById<TextView>(R.id.txtAiResult).text.toString()
            assertThat(result).isEqualTo("отчёт универсального режима")
        } finally {
            activity.finish()
        }
    }
}
