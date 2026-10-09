package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ObdParsersTest {

    @Test
    fun decodeDtc_p0171_and_systemLetters() {
        assertThat(ObdParsers.decodeDtc(0x0171)).isEqualTo("P0171")
        assertThat(ObdParsers.decodeDtc(0x0300)).isEqualTo("P0300")
        assertThat(ObdParsers.decodeDtc(0x0420)).isEqualTo("P0420")
        assertThat(ObdParsers.decodeDtc(0x4000).first()).isEqualTo('C')
        assertThat(ObdParsers.decodeDtc(0x8000).first()).isEqualTo('B')
        assertThat(ObdParsers.decodeDtc(0xC000).first()).isEqualTo('U')
    }

    @Test
    fun parseDtcPayload_mode03_withCount() {
        val codes = ObdParsers.parseDtcPayload("43 03 01 71 03 00 04 20", "43")
        assertThat(codes).containsExactly("P0171", "P0300", "P0420").inOrder()
    }

    @Test
    fun parseDtcPayload_mode03_withoutCount() {
        // first byte 0xAB is not a plausible count ( > 32 )
        val codes = ObdParsers.parseDtcPayload("43AB017103000420", "43")
        assertThat(codes).isNotEmpty()
    }

    @Test
    fun parseDtcPayload_mode07_and_0A() {
        assertThat(ObdParsers.parseDtcPayload("470171", "47")).contains("P0171")
        assertThat(ObdParsers.parseDtcPayload("4A0171", "4A")).contains("P0171")
    }

    @Test
    fun parseDtcPayload_errorsAndEmpty() {
        assertThat(ObdParsers.parseDtcPayload("NO DATA", "43")).isEmpty()
        assertThat(ObdParsers.parseDtcPayload("ERROR", "43")).isEmpty()
        assertThat(ObdParsers.parseDtcPayload("UNABLE TO CONNECT", "43")).isEmpty()
        assertThat(ObdParsers.parseDtcPayload("430000", "43")).isEmpty()
    }

    @Test
    fun parseDtcPayload_skipsZerosAndDedups() {
        val codes = ObdParsers.parseDtcPayload("4303017100000171", "43")
        assertThat(codes).containsExactly("P0171")
    }

    @Test
    fun parseVinPayload_asciiAndNodata() {
        val vinHex = "4902" + "VF3DEMO0AI0SCAN01".map { "%02X".format(it.code) }.joinToString("")
        val vin = ObdParsers.parseVinPayload(vinHex)
        assertThat(vin).isNotNull()
        assertThat(vin!!.length).isAtLeast(8)
        assertThat(vin).startsWith("VF3")

        assertThat(ObdParsers.parseVinPayload("NO DATA")).isNull()
        assertThat(ObdParsers.parseVinPayload("49024142")).isNull() // too short
    }

    @Test
    fun parseReadiness_milAndMonitors() {
        val on = ObdParsers.parseReadiness("410183070F0E")
        assertThat(on).isNotNull()
        assertThat(on!!.milOn).isTrue()
        assertThat(on.dtcCount).isEqualTo(3)
        assertThat(on.lines.any { it.contains("бензин", ignoreCase = true) }).isTrue()

        val off = ObdParsers.parseReadiness("410100000000")
        assertThat(off!!.milOn).isFalse()
        assertThat(off.dtcCount).isEqualTo(0)

        val diesel = ObdParsers.parseReadiness("4101830F0F0E")
        assertThat(diesel!!.lines.any { it.contains("дизель", ignoreCase = true) }).isTrue()

        assertThat(ObdParsers.parseReadiness("NO DATA")).isNull()
    }

    @Test
    fun parseFreezeFrame_triggerAndEmpty() {
        val report = ObdParsers.parseFreezeFrame("42020171", listOf("RPM" to "800"))
        assertThat(report).contains("P0171")
        assertThat(report).contains("RPM: 800")

        val empty = ObdParsers.parseFreezeFrame("42020000", emptyList())
        assertThat(empty).contains("нет кадра")
    }

    @Test
    fun parseProtocolNumber_validAndJunk() {
        assertThat(ObdParsers.parseProtocolNumber("6")).isEqualTo("6")
        assertThat(ObdParsers.parseProtocolNumber("A")).isEqualTo("A")
        assertThat(ObdParsers.parseProtocolNumber("OK")).isNull()
        assertThat(ObdParsers.parseProtocolNumber("0")).isNull()
        assertThat(ObdParsers.parseProtocolNumber("A0")).isNull()
        assertThat(ObdParsers.parseProtocolNumber("ERROR")).isNull()
        assertThat(ObdParsers.parseProtocolNumber("?")).isNull()
    }

    @Test
    fun summarizeMode06_nodataAndSid() {
        assertThat(ObdParsers.summarizeMode06("NO DATA")).contains("нет данных")
        assertThat(ObdParsers.summarizeMode06("46010100000000")).contains("Mode 06")
    }

    @Test
    fun fuelTypeFromPid51_mapsStandardValues() {
        assertThat(ObdParsers.fuelTypeFromPid51("41 51 01")).isEqualTo("petrol")
        assertThat(ObdParsers.fuelTypeFromPid51("41510400")).isEqualTo("diesel")
        assertThat(ObdParsers.fuelTypeFromPid51("41 51 13")).isEqualTo("diesel")
        assertThat(ObdParsers.fuelTypeFromPid51("415109")).isEqualTo("petrol")
        // 0x11 / 0x13 — гибриды, но ДВС у них бензиновый и дизельный соответственно
        assertThat(ObdParsers.fuelTypeFromPid51("415111")).isEqualTo("petrol")
        assertThat(ObdParsers.fuelTypeFromPid51("415113")).isEqualTo("diesel")
        // газ, электричество и мусор список моторов не сужают
        assertThat(ObdParsers.fuelTypeFromPid51("415105")).isNull()
        assertThat(ObdParsers.fuelTypeFromPid51("415108")).isNull()
        assertThat(ObdParsers.fuelTypeFromPid51("NO DATA")).isNull()
        assertThat(ObdParsers.fuelTypeFromPid51("")).isNull()
    }
}
