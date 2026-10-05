package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EcuProfilesTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun all_and_byId() {
        val all = EcuProfiles.all(app)
        assertThat(all).isNotEmpty()
        val psa = EcuProfiles.byId(app, "psa_diesel")
        assertThat(psa).isNotNull()
        assertThat(psa!!.pids).isNotEmpty()
        assertThat(psa.pids.any { it.command.startsWith("22") }).isTrue()
    }

    @Test
    fun matchByVin() {
        assertThat(EcuProfiles.matchByVin(app, "VF3DEMO0AI0SCAN01")?.id).isEqualTo("psa_diesel")
    }

    @Test
    fun toPidDef_mode22() {
        val def = EcuProfiles.toPidDef(
            command = "22F187",
            name = "ECU id",
            unit = "",
            bytes = 2,
            scale = 1.0
        )
        assertThat(def.decode).isEqualTo(PidDef.Decode.MODE22)
        assertThat(def.command).isEqualTo("22F187")
        assertThat(def.formula(listOf(0x01, 0x00))).isEqualTo(256.0)
    }
}
