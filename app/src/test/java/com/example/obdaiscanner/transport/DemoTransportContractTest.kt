package com.example.obdaiscanner.transport

import com.example.obdaiscanner.ObdParsers
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

class DemoTransportContractTest {

    private lateinit var transport: DemoTransport

    @Before
    fun setUp() {
        transport = DemoTransport()
        transport.connect()
        // ATH0 + ATE0 — как после init ObdManager
        exchange("ATE0")
        exchange("ATH0")
    }

    @After
    fun tearDown() {
        transport.disconnect()
    }

    @Test
    fun atInit_replies() {
        val z = exchange("ATZ")
        assertThat(z.uppercase()).contains("ELM327")
        assertThat(exchange("ATE0").uppercase()).contains("OK")
        assertThat(exchange("ATH0").uppercase()).contains("OK")
        assertThat(exchange("ATSP0").uppercase()).contains("OK")
    }

    @Test
    fun mode01_pids() {
        fun compact(cmd: String) = exchange(cmd).replace(" ", "").uppercase()
        assertThat(compact("0100")).contains("4100")
        assertThat(compact("010C")).contains("410C")
        assertThat(compact("0105")).contains("4105")
    }

    @Test
    fun dtc_and_clear() {
        val raw03 = exchange("03").replace(" ", "").uppercase()
        val codes = ObdParsers.parseDtcPayload(raw03, "43")
        assertThat(codes).containsAtLeast("P0171", "P0300", "P0420")

        exchange("04")
        val after = ObdParsers.parseDtcPayload(exchange("03"), "43")
        assertThat(after).isEmpty()

        val milHex = exchange("0101").replace(" ", "").uppercase()
        val idx = milHex.indexOf("4101")
        assertThat(idx).isAtLeast(0)
        val a = milHex.substring(idx + 4, idx + 6).toInt(16)
        assertThat(a and 0x80).isEqualTo(0)
    }

    @Test
    fun vin_and_uds() {
        val vin = ObdParsers.parseVinPayload(exchange("0902"))
        assertThat(vin).isNotNull()
        assertThat(vin!!.length).isAtLeast(8)

        val uds = exchange("22F187").replace(" ", "").uppercase()
        assertThat(uds.contains("62F187") || uds.contains("NODATA")).isTrue()
    }

    @Test
    fun disconnect_readDoesNotHang() {
        transport.disconnect()
        val buf = ByteArray(16)
        val n = transport.read(buf, timeoutMs = 200)
        assertThat(n).isLessThan(1)
    }

    private fun exchange(cmd: String): String {
        transport.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        val sb = StringBuilder()
        val buf = ByteArray(256)
        val deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline) {
            val n = transport.read(buf, 100)
            if (n > 0) {
                sb.append(String(buf, 0, n, Charsets.US_ASCII))
                if (sb.contains(">")) break
            }
        }
        return sb.toString().replace(">", "").trim()
    }
}
