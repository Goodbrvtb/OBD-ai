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

/**
 * Регресс: экран PSA открывался пустым, если карта ЭБУ уже определена на «Подключении».
 *
 * Connect после VIN делает identify + autoSelectProfile + discoverSupportedPids, поэтому
 * в ObdSession уже лежат lastIdentity и lastFoundSensors (значения — NaN). PsaActivity
 * по этому признаку не запускал скан, а своих значений у нового окна нет — списка не было.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PsaScreenReadingsTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        DebugLog.enabled = false
        PsaOemCatalog.ensureLoaded(app)
        PsaOemCatalog.resetSession()
        ObdSession.clearSupportedSensors()
        PsaOemCatalog.setActiveProfile(app, PsaOemCatalog.profileList(app).first().id)
    }

    @After
    fun tearDown() {
        ObdSession.disconnect()
        PsaOemCatalog.resetSession()
    }

    @Test
    fun showsReadingsWhenConnectAlreadyIdentifiedEcuAndDiscoveredPids() {
        val manager = ObdSession.ensureManager()
        manager.setTransport(DemoTransport())
        manager.connect()
        ObdSession.markConnected("DEMO", "Двигатель", vinValue = "VF7DEMO0AI0SCAN01", brandIdValue = "psa")
        assertThat(PsaOemCatalog.isPsaSession()).isTrue()

        // Ровно то состояние, в котором экран PSA раньше оставался пустым:
        // ЭБУ опознан, карта выбрана, bitmask-датчики лежат в сессии.
        assertThat(PsaOemCatalog.identifyEcu(manager, reuseRecent = false).isKnown).isTrue()
        ObdSession.applySupportedPids(manager.discoverSupportedPids())
        assertThat(ObdSession.lastFoundSensors).isNotEmpty()
        assertThat(ObdSession.lastFoundSensors.none { it.value.isFinite() }).isTrue()

        val activity = Robolectric.buildActivity(PsaActivity::class.java).setup().get()
        try {
            val list = activity.findViewById<RecyclerView>(R.id.listPsa)
            waitUntil(activity) { list.adapter?.itemCount ?: 0 > 0 && ObdSession.sensorData.isNotEmpty() }

            // Скан обязан пройти в этом окне: значения приходят с шины, а не из кэша Connect.
            assertThat(ObdSession.sensorData).isNotEmpty()
            assertThat(list.adapter!!.itemCount).isGreaterThan(0)
            assertThat(activity.findViewById<View>(R.id.txtPsaEmpty).visibility).isEqualTo(View.GONE)
            // В карте должна быть хотя бы одна строка с числом, а не только «—».
            assertThat(hasNumericRow(activity, list)).isTrue()
            assertThat(activity.findViewById<TextView>(R.id.txtPsaStatus).text.toString()).isNotEmpty()
        } finally {
            activity.finish()
        }
    }

    private fun rowValues(activity: PsaActivity, list: RecyclerView): List<String> {
        layout(activity, list)
        return (0 until list.childCount).map { i ->
            list.getChildAt(i).findViewById<TextView>(R.id.txtSensorValue).text.toString()
        }
    }

    private fun hasNumericRow(activity: PsaActivity, list: RecyclerView): Boolean =
        rowValues(activity, list).any { value ->
            val head = value.substringBefore(' ')
            head.isNotEmpty() && head != "—" && head.toDoubleOrNull() != null
        }

    private fun layout(activity: PsaActivity, list: RecyclerView) {
        shadowOf(Looper.getMainLooper()).idle()
        list.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        list.layout(0, 0, 1080, 1920)
    }

    /** Крутим main-looper (Robolectric держит его paused) и ждём фоновый скан. */
    private fun waitUntil(activity: PsaActivity, timeoutMs: Long = 20_000, condition: () -> Boolean) {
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
