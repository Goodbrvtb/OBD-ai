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
        assertThat(def.candidate).isFalse()
    }

    @Test
    fun toPidDef_candidate_flag() {
        val def = EcuProfiles.toPidDef(
            command = "221101",
            name = "Темп. масла АКПП",
            unit = "°C",
            bytes = 1,
            offset = -40.0,
            candidate = true
        )
        assertThat(def.candidate).isTrue()
    }

    @Test
    fun everyProfile_hasIso14229IdentityDids() {
        val identity = listOf("22F187", "22F18C", "22F190", "22F191")
        for (profile in EcuProfiles.all(app)) {
            assertThat(profile.pids.map { it.command.uppercase() })
                .containsAtLeastElementsIn(identity)
            assertThat(profile.detectCommands.map { it.uppercase() })
                .containsAtLeastElementsIn(identity)
        }
    }

    @Test
    fun udsProfile_hasMirroredObdOnUdsCandidates() {
        val vag = EcuProfiles.byId(app, "vag_uds")!!
        val rpm = vag.pids.single { it.command.uppercase() == "22F40C" }
        assertThat(rpm.candidate).isTrue()
        assertThat(rpm.name).contains("не проверено")
        // кодирование зеркала совпадает с Mode 01 PID 0x0C: (256A+B)/4
        assertThat(rpm.formula(listOf(0x1F, 0x40))).isEqualTo(2000.0)
        // остальные зеркала из диапазона F400 (J1979-2) на месте
        assertThat(vag.pids.map { it.command.uppercase() })
            .containsAtLeast("22F405", "22F40D", "22F4A6", "22F810")
    }

    @Test
    fun candidateFlag_matchesNameMarking() {
        for (profile in EcuProfiles.all(app)) {
            for (pid in profile.pids) {
                assertThat(pid.candidate).isEqualTo(pid.name.contains("не проверено"))
            }
        }
    }

    @Test
    fun legacyProfiles_haveNoObdOnUdsCandidates() {
        val psa = EcuProfiles.byId(app, "psa_diesel")!!
        assertThat(psa.pids.none { it.command.uppercase().startsWith("22F4") }).isTrue()
        assertThat(psa.pids.any { it.candidate }).isFalse()
    }
}
