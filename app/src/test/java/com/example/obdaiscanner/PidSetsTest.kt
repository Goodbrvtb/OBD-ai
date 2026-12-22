package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.obdaiscanner.transport.ObdTransport
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PidSetsTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PidSets.setSelected(app, null)
        PidSets.imported(app).forEach { PidSets.delete(app, it.id) }
    }

    @Test
    fun bundledSetsLoad() {
        val sets = PidSets.bundled(app)
        assertThat(sets.size).isAtLeast(10)
        assertThat(sets.totalPids()).isAtLeast(2000)
        sets.forEach { set ->
            assertThat(set.id).isNotEmpty()
            assertThat(set.title).isNotEmpty()
            assertThat(set.pids).isNotEmpty()
            set.pids.forEach { pid ->
                assertThat(pid.pidSetId).isEqualTo(set.id)
                assertThat(pid.fromPidSet).isTrue()
                assertThat(PidFormula.isSupported(pid.expr)).isTrue()
            }
        }
    }

    @Test
    fun vazSetKeepsHeadersAndFormulas() {
        val vaz = PidSets.byId(app, "vaz_kwp")
        assertThat(vaz).isNotNull()
        assertThat(vaz!!.initString).contains("ATSH8110F1")
        assertThat(vaz.pids.any { it.pidHeader.isNotBlank() }).isTrue()
        val rpm = vaz.pids.firstOrNull { it.expr.contains("256") }
        assertThat(rpm).isNotNull()
    }

    @Test
    fun selectedRoundTrip() {
        PidSets.setSelected(app, "vaz_kwp")
        assertThat(PidSets.selectedId(app)).isEqualTo("vaz_kwp")
        assertThat(PidSets.selected(app)?.title).contains("ВАЗ")
        PidSets.setSelected(app, null)
        assertThat(PidSets.selected(app)).isNull()
    }

    @Test
    fun parseCsv_withHeaderAndUnsupportedRows() {
        val csv = """
            "Name","ShortName","ModeAndPID","Equation","Min Value","Max Value","Units","Header"
            "Обороты","RPM","2101","((A*256)+B)/4","0","8000","rpm","8110F1"
            "Напряжение","U","2101","E*18.79/255","0","25","V","8110F1"
            "Передача","G","21C18001","Lookup(A::1='P':2='R')","0","0","-","6A8"
            "Мусор","X","zzz","A","0","0","",""
        """.trimIndent()

        val parsed = PidSets.parseCsvSet(csv, "csv_test", "Тест")
        assertThat(parsed.set.pids).hasSize(2)
        assertThat(parsed.skipped).isEqualTo(2)
        assertThat(parsed.set.pids[0].pidHeader).isEqualTo("8110F1")
        assertThat(parsed.set.pids[0].decode).isEqualTo(PidDef.Decode.MODE21)
        assertThat(parsed.set.pids[1].unit).isEqualTo("V")
        assertThat(parsed.set.pids[0].formula(listOf(0x1A, 0xF8))).isEqualTo(1726.0)
    }

    @Test
    fun parseCsv_semicolonDelimiter() {
        val csv = "Name;ModeAndPID;Equation;Units;Header\n" +
            "Скорость;22000D;A;км/ч;8311F1\n"
        val parsed = PidSets.parseCsvSet(csv, "csv_semi", "Тест ;")
        assertThat(parsed.set.pids).hasSize(1)
        assertThat(parsed.set.pids[0].command).isEqualTo("22000D")
        assertThat(parsed.set.pids[0].decode).isEqualTo(PidDef.Decode.MODE22)
    }

    @Test
    fun decodeText_cp1251() {
        val text = "Обороты;2101;A;об/мин;8110F1"
        val bytes = text.toByteArray(charset("windows-1251"))
        assertThat(PidSets.decodeText(bytes)).isEqualTo(text)
    }

    @Test
    fun importAndDelete() {
        val csv = "Name,ModeAndPID,Equation,Units,Header\n" +
            "Тест обороты,2101,(A*256+B)/4,об/мин,8110F1\n"
        val result = PidSets.importCsv(app, "my set.csv", csv.toByteArray())
        assertThat(result.ok).isTrue()
        assertThat(result.imported).isEqualTo(1)
        assertThat(PidSets.selectedId(app)).isEqualTo("csv_my_set")

        val imported = PidSets.imported(app)
        assertThat(imported.map { it.id }).contains("csv_my_set")
        assertThat(imported.first { it.id == "csv_my_set" }.imported).isTrue()

        assertThat(PidSets.delete(app, "csv_my_set")).isTrue()
        assertThat(PidSets.selectedId(app)).isEmpty()
        assertThat(PidSets.imported(app).map { it.id }).doesNotContain("csv_my_set")
    }

    @Test
    fun importRejectsFileWithoutSupportedPids() {
        val csv = "Name,ModeAndPID,Equation\n" +
            "Передача,21C18001,Lookup(A::1='P')\n"
        val result = PidSets.importCsv(app, "bad.csv", csv.toByteArray())
        assertThat(result.ok).isFalse()
        assertThat(result.error).isNotEmpty()
    }

    @Test
    fun connectWithContext_usesAutoProtocolAndIgnoresExtendedPidSettings() {
        PidSets.setSelected(app, "vaz_kwp")
        AppPrefs.setElmProtocolId(app, 6)
        ElmInitCatalog.setSelectedId(app, ElmInitCatalog.CUSTOM)
        ElmInitCatalog.setCustomText(app, "ATSH8110F1\nATSP5")
        val transport = RecordingTransport()
        val obd = ObdManager(transport)
        try {
            obd.connect(app)
            assertThat(obd.activePidSet).isNull()
            assertThat(transport.commands).contains("ATSP0")
            assertThat(transport.commands).doesNotContain("ATSP5")
            assertThat(transport.commands).doesNotContain("ATSH8110F1")
        } finally {
            AppPrefs.setElmProtocolId(app, ProtocolCatalog.AUTO)
            ElmInitCatalog.setSelectedId(app, ElmInitCatalog.AUTO)
            ElmInitCatalog.setCustomText(app, "")
            PidSets.setSelected(app, null)
        }
    }

    private class RecordingTransport : ObdTransport {
        val commands = mutableListOf<String>()
        private val rx = ArrayDeque<Byte>()
        override var isConnected = false

        override fun connect() {
            isConnected = true
        }

        override fun disconnect() {
            isConnected = false
        }

        override fun write(data: ByteArray) {
            val cmd = String(data, Charsets.US_ASCII).trim().trimEnd('\r', '\n')
            commands += cmd
            val answer = if (cmd == "ATDPN") "A6" else "OK"
            (answer + "\r\r>").forEach { rx.addLast(it.code.toByte()) }
        }

        override fun read(buffer: ByteArray, timeoutMs: Long): Int {
            var n = 0
            while (n < buffer.size && rx.isNotEmpty()) buffer[n++] = rx.removeFirst().toByte()
            return n
        }
    }

    private fun List<PidSet>.totalPids(): Int = sumOf { it.pids.size }
}
