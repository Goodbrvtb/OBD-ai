package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkLogAndPrefsTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        WorkLog.init(app)
        WorkLog.deleteAllSaved()
        if (WorkLog.hasActiveSession()) WorkLog.endSession()
        WorkLog.clear()
    }

    @After
    fun tearDown() {
        if (WorkLog.hasActiveSession()) WorkLog.endSession()
        WorkLog.deleteAllSaved()
        WorkLog.clear()
    }

    @Test
    fun sessionLifecycle() {
        WorkLog.startSession(conn = "Демо", ecu = "ECM", vin = "VF3TEST", profile = "demo")
        assertThat(WorkLog.hasActiveSession()).isTrue()
        WorkLog.append("sensor RPM=800")
        WorkLog.append("DTC P0171")

        val current = WorkLog.currentSessionInfo()
        assertThat(current).isNotNull()
        assertThat(WorkLog.snapshot()).contains("RPM=800")

        WorkLog.endSession()
        assertThat(WorkLog.hasActiveSession()).isFalse()

        val sessions = WorkLog.listSessions()
        assertThat(sessions).isNotEmpty()
        val saved = sessions.first { !it.isCurrent }
        val text = WorkLog.loadSessionText(saved)
        assertThat(text).contains("P0171")

        assertThat(WorkLog.deleteSession(saved)).isTrue()
        assertThat(WorkLog.listSessions().none { it.id == saved.id }).isTrue()
    }

    @Test
    fun appPrefs_roundTrip() {
        AppPrefs.setFontSp(app, 16f)
        assertThat(AppPrefs.fontSp(app)).isEqualTo(16f)

        AppPrefs.setPollSpeed(app, AppPrefs.SPEED_TURBO)
        assertThat(AppPrefs.pollSpeed(app)).isEqualTo(AppPrefs.SPEED_TURBO)
        assertThat(AppPrefs.pollTimeoutMs(app)).isEqualTo(500L)
        assertThat(AppPrefs.pollPauseMs(app)).isEqualTo(25L)

        AppPrefs.prefs(app).edit().putString(AppPrefs.KEY_LAST_MAC, "AA:BB:CC:DD:EE:FF").apply()
        assertThat(AppPrefs.prefs(app).getString(AppPrefs.KEY_LAST_MAC, null))
            .isEqualTo("AA:BB:CC:DD:EE:FF")

        // restore defaults for isolation
        AppPrefs.setFontSp(app, AppPrefs.FONT_DEFAULT)
        AppPrefs.setPollSpeed(app, AppPrefs.SPEED_FAST)
    }

    @Test
    fun vehicleProfile_fuelType_roundTrip() {
        val p = VehicleProfile(
            make = "Peugeot",
            model = "308",
            displacementL = "1.6",
            year = "2014",
            fuelType = VehicleProfile.FUEL_DIESEL
        )
        assertThat(p.fuelLabelRu()).isEqualTo("дизель")
        assertThat(p.label()).contains("дизель")
        val restored = VehicleProfile.fromJson(p.toJson())
        assertThat(restored.fuelType).isEqualTo(VehicleProfile.FUEL_DIESEL)
        assertThat(VehicleProfile.normalizeFuelType("бензин")).isEqualTo(VehicleProfile.FUEL_PETROL)
        VehicleProfiles.save(app, p)
        assertThat(VehicleProfiles.active(app).fuelType).isEqualTo(VehicleProfile.FUEL_DIESEL)
    }
}
