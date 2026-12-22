package com.example.obdaiscanner

import com.example.obdaiscanner.transport.ObdTransport
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Чтение PID набора расширенных PID: своя формула, свой ATSH, полный payload. */
class PidSetReadTest {

    private class StubTransport(private val responder: (String) -> String) : ObdTransport {

        override var isConnected: Boolean = false
            private set
        val sent = mutableListOf<String>()
        private val pending = ArrayDeque<ByteArray>()
        private var current: ByteArray? = null
        private var pos = 0

        override fun connect() {
            isConnected = true
        }

        override fun disconnect() {
            isConnected = false
        }

        override fun write(data: ByteArray) {
            val cmd = String(data, Charsets.US_ASCII).trim().trimEnd('\r')
            sent += cmd
            val answer = responder(cmd)
            pending.addLast((answer + "\r\r>").toByteArray(Charsets.US_ASCII))
        }

        override fun read(buffer: ByteArray, timeoutMs: Long): Int {
            val src = current ?: pending.removeFirstOrNull() ?: return 0
            val n = minOf(buffer.size, src.size - pos)
            System.arraycopy(src, pos, buffer, 0, n)
            pos += n
            if (pos >= src.size) {
                current = null
                pos = 0
            } else {
                current = src
            }
            return n
        }
    }

    private fun setOf(csv: String): List<PidDef> =
        PidSets.parseCsvSet(csv, "csv_test", "Тест").set.pids

    @Test
    fun readsFormulaOverFullPayload() {
        val defs = setOf(
            "Name,ModeAndPID,Equation,Units,Header\n" +
                "Обороты,2101,((A*256)+B)/4,об/мин,8110F1\n" +
                "Напряжение,2101,E*18.79/255,V,8110F1\n"
        )
        val stub = StubTransport { cmd -> if (cmd.startsWith("21")) "61010FA0006428" else "OK" }
        stub.connect()
        val obd = ObdManager(stub)

        val readings = obd.readPidsGrouped(defs)
        assertThat(readings.map { it.def.name })
            .containsExactly("Обороты", "Напряжение")

        val rpm = readings.first { it.def.name == "Обороты" }.value
        assertThat(rpm).isEqualTo(1000.0)
        val volts = readings.first { it.def.name == "Напряжение" }.value
        assertThat(volts).isWithin(0.001).of(40.0 * 18.79 / 255.0)
        assertThat(stub.sent).contains("ATSH8110F1")
    }

    @Test
    fun switchesHeaderPerPidGroup() {
        val defs = setOf(
            "Name,ModeAndPID,Equation,Units,Header\n" +
                "А,220101,A,V,740\n" +
                "Б,220102,A,V,745\n"
        )
        val stub = StubTransport { cmd ->
            when (cmd) {
                "220101" -> "62010164"
                "220102" -> "62010232"
                else -> "OK"
            }
        }
        stub.connect()
        val obd = ObdManager(stub)

        val readings = obd.readPidsGrouped(defs)
        assertThat(readings.map { it.value }).containsExactly(100.0, 50.0)
        assertThat(stub.sent).containsAtLeast("ATSH740", "ATSH745").inOrder()
    }

    @Test
    fun nodataGivesNoReadings() {
        val defs = setOf(
            "Name,ModeAndPID,Equation,Units,Header\n" +
                "Нет ответа,2101,A,V,8110F1\n"
        )
        val stub = StubTransport { cmd -> if (cmd.startsWith("21")) "NO DATA" else "OK" }
        stub.connect()
        val obd = ObdManager(stub)

        assertThat(obd.readPidsGrouped(defs)).isEmpty()
    }

    @Test
    fun extPidsAreSeparateFromStandardDiscovery() {
        val defs = setOf(
            "Name,ModeAndPID,Equation,Units,Header\n" +
                "Тест,2101,A,V,8110F1\n"
        )
        val stub = StubTransport { "OK" }
        stub.connect()
        val obd = ObdManager(stub)
        obd.applyPidSet(
            PidSet("csv_test", "Тест", "", "", defs, imported = true)
        )

        assertThat(obd.effectivePids().map { it.name }).contains("Тест")
        val discovered = obd.discoverSupportedPids().map { it.name }
        assertThat(discovered).doesNotContain("Тест")

        obd.applyPidSet(null)
        assertThat(obd.effectivePids().map { it.name }).doesNotContain("Тест")
    }
}
