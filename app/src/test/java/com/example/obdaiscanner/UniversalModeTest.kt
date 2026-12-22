package com.example.obdaiscanner

import com.example.obdaiscanner.transport.DemoTransport
import com.example.obdaiscanner.transport.ObdTransport
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class UniversalModeTest {

    @Test
    fun discoverUniversalSensors_quick_keepsOnlyAnsweredCommands() {
        val answers = mutableMapOf(
            "0100" to maskResponse(0x00, setOf(0x01, 0x0C, 0x0D), more = true),
            "0120" to maskResponse(0x20, emptySet(), more = false),
            "010C" to "410C1F40",
            "0101" to "41018300"
        )
        val obd = ObdManager(ScriptedTransport(answers))
        obd.connect()
        obd.prepareUniversalMode()

        val found = obd.discoverUniversalSensors(full = false)

        val commands = found.map { it.def.command.uppercase() }
        assertThat(commands).contains("010C")
        // одна команда 0101 даёт два датчика: MIL и число ошибок
        assertThat(found.count { it.def.command == "0101" }).isEqualTo(2)
        assertThat(commands).doesNotContain("010D")
        val rpm = found.first { it.def.command == "010C" }.value
        assertThat(rpm).isWithin(0.01).of(2000.0)
        assertThat(found.first { it.def.name.contains("MIL") }.value).isEqualTo(1.0)
        assertThat(found.first { it.def.name.contains("Ошибок") }.value).isEqualTo(3.0)
    }

    @Test
    fun discoverUniversalSensors_full_addsSensorHiddenByBitmask() {
        val answers = mutableMapOf(
            "0100" to maskResponse(0x00, setOf(0x0C), more = false),
            "010C" to "410C0FA0",
            "0143" to "41438010"
        )
        val obd = ObdManager(ScriptedTransport(answers))
        obd.connect()
        obd.prepareUniversalMode()

        val quick = obd.discoverUniversalSensors(full = false).map { it.def.command.uppercase() }
        assertThat(quick).contains("010C")
        assertThat(quick).doesNotContain("0143")

        val full = obd.discoverUniversalSensors(full = true).map { it.def.command.uppercase() }
        assertThat(full).containsAtLeast("010C", "0143")
    }

    @Test
    fun discoverUniversalSensors_withoutBitmask_probesWholeCatalog() {
        val obd = ObdManager(ScriptedTransport(mutableMapOf("010C" to "410C1F40")))
        obd.connect()
        obd.prepareUniversalMode()
        val found = obd.discoverUniversalSensors(full = true)
        assertThat(found.map { it.def.command.uppercase() }).contains("010C")
    }

    @Test
    fun parseDtcPayload_multipleEcusInBroadcastFrame() {
        val codes = ObdParsers.parseDtcPayload(
            "4303017103000420430201420300",
            "43"
        )
        assertThat(codes).containsExactly("P0171", "P0300", "P0420", "P0142").inOrder()
    }

    @Test
    fun parseDtcPayload_mode07_withoutCount_multipleCodes() {
        assertThat(ObdParsers.parseDtcPayload("4701710142", "47"))
            .containsExactly("P0171", "P0142").inOrder()
    }

    @Test
    fun stripElmFraming_handlesCarriageReturnLineEndings() {
        val obd = ObdManager(DemoTransport())
        val raw = "014\r0: 43 03 01 71\r1: 03 00 04 20\r"
        val stripped = obd.stripElmFraming(raw).replace(Regex("\\s+"), "")
        assertThat(stripped).isEqualTo("4303017103000420")
    }

    @Test
    fun clearDtcsConfirmed_reportsNotAcceptedWhenEcuRefuses() {
        val obd = ObdManager(ScriptedTransport(mutableMapOf()))
        obd.connect()
        obd.prepareUniversalMode()
        val result = obd.clearDtcsConfirmed()
        assertThat(result.accepted).isFalse()
    }

    private fun maskResponse(base: Int, pids: Set<Int>, more: Boolean): String {
        val bytes = IntArray(4)
        pids.filter { it in base + 1..base + 32 }.forEach { pid ->
            val d = pid - base - 1
            bytes[d / 8] = bytes[d / 8] or (0x80 shr (d % 8))
        }
        if (more) bytes[3] = bytes[3] or 0x01
        return "41%02X".format(base) + bytes.joinToString("") { "%02X".format(it) }
    }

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
}
