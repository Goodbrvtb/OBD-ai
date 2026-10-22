package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.obdaiscanner.transport.DemoTransport
import com.example.obdaiscanner.transport.ObdTransport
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
    fun readFuelType_demoReturnsPetrol() {
        assertThat(manager.readFuelType()).isEqualTo("petrol")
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
    fun effectivePids_keepsSeveralSensorsPerCommand() {
        manager.selectModule(VehicleCatalog.moduleById("broadcast"))
        val pid0101 = manager.effectivePids().filter { it.command == "0101" }
        assertThat(pid0101.map { it.name })
            .containsExactly("MIL (Check Engine)", "Ошибок в памяти")
    }

    @Test
    fun effectivePids_profileMode01_doesNotDuplicateModuleRow() {
        manager.selectModule(VehicleCatalog.moduleById("ecm"))
        manager.applyProfile(EcuProfiles.byId(app, "psa_diesel"))
        val coolant = manager.effectivePids().filter { it.command == "0105" }
        assertThat(coolant).hasSize(1)
        assertThat(coolant.first().name).isEqualTo("Темп. охл. жидкости")
    }

    @Test
    fun scanFoundSensors_bitmaskCatalog_findsDemoSensors() {
        manager.selectModule(VehicleCatalog.moduleById("broadcast"))
        val found = manager.scanFoundSensors()
        assertThat(found.size).isAtLeast(15)
        assertThat(found.map { it.def.name })
            .containsAtLeast("Обороты двигателя", "Темп. охл. жидкости")
        // датчики, которых нет в bitmask демо-ЭБУ, в список не попадают
        assertThat(found.map { it.def.command }).doesNotContain("0164")
    }

    @Test
    fun discoverSupportedPids_withoutBitmask_probesWholeCatalog() {
        val silent = ObdManager(ScriptedTransport(mapOf("0100" to "NO DATA", "010C" to "410C1F40")))
        silent.connect()
        val commands = silent.discoverSupportedPids().map { it.command.uppercase() }
        // bitmask недоступен — фильтровать нечем, значит берём весь каталог Mode 01
        assertThat(commands).contains("010C")
        assertThat(commands.size).isAtLeast(100)
    }

    @Test
    fun discoverSupportedPids_readsVoltageAnsweredWithoutMaskBit() {
        // Часть ЭБУ отвечает на 0142, не заявляя блок 0x40 в маске
        val obd = ObdManager(
            ScriptedTransport(
                mapOf(
                    "0100" to "4100983B8013",
                    "0120" to "4120801A8000",
                    "0142" to "414236B0"
                )
            )
        )
        obd.connect()
        val commands = obd.discoverSupportedPids().map { it.command.uppercase() }
        assertThat(commands).contains("0142")
    }

    @Test
    fun discoverSupportedPids_unionsMasksOfSeveralEcus() {
        // broadcast 7DF: два блока ответили на 0140, бит 0x42 есть только у второго
        val obd = ObdManager(
            ScriptedTransport(
                mapOf(
                    "0100" to "410000000001",
                    "0120" to "412000000001",
                    "0140" to "414000000000" + "414040000000"
                )
            )
        )
        obd.connect()
        val commands = obd.discoverSupportedPids().map { it.command.uppercase() }
        assertThat(commands).contains("0142")
    }

    @Test
    fun scanFoundSensors_addsSensorsHiddenByBitmask() {
        // Маска заявляет только 010C; 0143 блок отдаёт, но в маске не выставляет
        val obd = ObdManager(
            ScriptedTransport(
                mapOf(
                    "0100" to "410000100000",
                    "010C" to "410C1F40",
                    "0143" to "41438010"
                )
            )
        )
        obd.connect()
        val found = obd.scanFoundSensors().map { it.def.command.uppercase() }
        assertThat(found).containsAtLeast("010C", "0143")
    }

    /** Транспорт с заданными ответами: всё, что не описано, отвечает NO DATA. */
    private class ScriptedTransport(private val answers: Map<String, String>) : ObdTransport {
        private val rx = ArrayDeque<Byte>()
        override var isConnected: Boolean = false
            private set

        override fun connect() {
            isConnected = true
        }

        override fun disconnect() {
            isConnected = false
        }

        override fun write(data: ByteArray) {
            val cmd = String(data, Charsets.US_ASCII).trim()
            val reply = answers.entries.firstOrNull { cmd.equals(it.key, ignoreCase = true) }?.value
                ?: if (cmd.startsWith("AT")) "OK" else "NO DATA"
            (reply + "\r\r>").toByteArray(Charsets.US_ASCII).forEach { rx.addLast(it) }
        }

        override fun read(buffer: ByteArray, timeoutMs: Long): Int {
            if (!isConnected) return -1
            var n = 0
            while (n < buffer.size && rx.isNotEmpty()) buffer[n++] = rx.removeFirst()
            if (n == 0) Thread.sleep(5)
            return n
        }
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
