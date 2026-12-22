package com.example.obdaiscanner

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.obdaiscanner.transport.DemoTransport
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Смоук универсального режима: обнаружение, живые значения и чтение DTC с расшифровкой. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UniversalModeScreenTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        DebugLog.enabled = false
        ObdSession.disconnect()
        val manager = ObdSession.ensureManager()
        manager.setTransport(DemoTransport())
        manager.connect()
        ObdSession.markConnected(
            conn = "DEMO",
            ecu = "Все ЭБУ (broadcast 7DF)",
            moduleIdValue = "broadcast",
            brandIdValue = "generic"
        )
    }

    @After
    fun tearDown() {
        ObdSession.disconnect()
    }

    @Test
    fun discoversSensors_pollsValues_andReadsDtcs() {
        val activity = Robolectric.buildActivity(UniversalActivity::class.java).setup().get()
        try {
            val sensors = activity.findViewById<RecyclerView>(R.id.listUniversalSensors)
            waitUntil(activity) {
                ObdSession.supportedPids.isNotEmpty() &&
                    ObdSession.sensorData.isNotEmpty() &&
                    (sensors.adapter?.itemCount ?: 0) > 0
            }
            assertThat(sensors.visibility).isEqualTo(View.VISIBLE)

            waitUntil(activity) { ObdSession.lastDtcs.isNotEmpty() }
            activity.findViewById<View>(R.id.btnUniversalTabDtc).performClick()
            val dtcList = activity.findViewById<RecyclerView>(R.id.listUniversalDtc)
            waitUntil(activity) { (dtcList.adapter?.itemCount ?: 0) > 0 }
            assertThat(activity.findViewById<View>(R.id.layoutUniversalDtc).visibility)
                .isEqualTo(View.VISIBLE)
            val mil = activity.findViewById<TextView>(R.id.txtUniversalMil).text.toString()
            assertThat(mil).contains("MIL")
        } finally {
            activity.finish()
        }
    }

    private fun waitUntil(activity: UniversalActivity, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(condition()).isTrue()
    }
}
