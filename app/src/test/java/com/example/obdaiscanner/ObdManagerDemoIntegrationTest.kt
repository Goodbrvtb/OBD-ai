package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.obdaiscanner.transport.DemoTransport
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ObdManagerDemoIntegrationTest {

    private lateinit var app: Application
    private lateinit var manager: ObdManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        DebugLog.enabled = false
        manager = ObdManager(DemoTransport())
        manager.connect()
    }

    @After
    fun tearDown() {
        manager.disconnect()
    }

    @Test
    fun connect_vin_dtc_pid() {
        assertThat(manager.isConnected).isTrue()

        val vin = manager.readVin()
        assertThat(vin).isNotNull()
        assertThat(vin!!.length).isAtLeast(8)

        val dtcs = manager.readDtcs()
        assertThat(dtcs).containsAtLeast("P0171", "P0300", "P0420")

        val rpmDef = VehicleCatalog.findPid("010C")!!
        val rpm = manager.readPid(rpmDef)
        assertThat(rpm).isNotNull()
        assertThat(rpm!!).isGreaterThan(0.0)
    }

    @Test
    fun detectEcu_completes() {
        val result = manager.detectEcu(app, preferredProfileId = "psa_diesel")
        assertThat(result.notes).isNotEmpty()
        // Demo VIN VF3 → PSA profile expected
        assertThat(result.vin).isNotNull()
    }

    @Test
    fun runService_freezeAndReadiness() {
        val freeze = ServiceProcedures.ALL.first { it.action == ServiceAction.FREEZE_FRAME }
        val readiness = ServiceProcedures.ALL.first { it.action == ServiceAction.READINESS }

        val ff = manager.runService(freeze)
        assertThat(ff.report).isNotEmpty()

        val rd = manager.runService(readiness)
        assertThat(rd.report).isNotEmpty()
        assertThat(rd.report.uppercase()).contains("MIL")
    }

    @Test
    fun runService_vazActuator_pulsesThenStops() {
        val mil = ServiceProcedures.ALL.first { it.id == "vaz_act_mil" }
        val result = manager.runService(mil)
        assertThat(result.ok).isTrue()
        assertThat(result.report).contains("принял включение")
        assertThat(result.report).contains("1001")
        assertThat(result.report).contains("стоп")
    }

    @Test
    fun runService_unknownActuator_reportsNotConfirmed() {
        val bogus = ServiceProcedure(
            id = "bogus_act",
            title = "Нет такого",
            description = "",
            category = "Исполнители",
            action = ServiceAction.ACTUATOR,
            moduleIds = setOf("ecm"),
            startCommands = listOf("B101"),
            stopCommands = listOf("B102"),
            holdMs = 5000
        )
        val result = manager.runService(bogus)
        assertThat(result.ok).isFalse()
        assertThat(result.report).contains("не подтвердил")
        assertThat(result.report).contains("1001")
        assertThat(result.report).doesNotContain("Удержание")
    }

    @Test
    fun selectModule_thenPidStillWorks() {
        val abs = VehicleCatalog.moduleById("abs")
        manager.selectModule(abs)
        manager.selectModule(VehicleCatalog.moduleById("ecm"))
        val rpm = manager.readPid(VehicleCatalog.findPid("010C")!!)
        assertThat(rpm).isNotNull()
    }

    @Test
    fun clearDtcs_service() {
        val clear = manager.clearDtcs()
        assertThat(clear.uppercase()).contains("44")
        assertThat(manager.readDtcs()).isEmpty()
        val mil = manager.readMilStatus()
        assertThat(mil.first).isFalse()
    }

    @Test
    fun clearPsaDtcs_acceptsMode04AndUds() {
        val result = manager.clearPsaDtcs()
        assertThat(result.accepted).isTrue()
        assertThat(result.mode04.uppercase()).contains("44")
        assertThat(result.uds.uppercase()).contains("54")
        assertThat(manager.readDtcs()).isEmpty()
    }
}
