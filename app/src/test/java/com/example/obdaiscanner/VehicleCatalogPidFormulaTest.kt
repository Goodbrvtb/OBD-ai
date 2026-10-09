package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class VehicleCatalogPidFormulaTest {

    private fun formula(cmd: String, bytes: List<Int>): Double? {
        val def = VehicleCatalog.findPid(cmd) ?: error("PID $cmd not found")
        return def.formula(bytes)
    }

    @Test
    fun rpm_coolant_stft() {
        assertThat(formula("010C", listOf(0x1F, 0x40))).isEqualTo(2000.0)
        assertThat(formula("0105", listOf(0x64))).isEqualTo(60.0)
        assertThat(formula("0106", listOf(0x80))).isEqualTo(0.0)
    }

    @Test
    fun maf_voltage_timing_fuelRate() {
        assertThat(formula("0110", listOf(0x01, 0x2C))).isEqualTo(3.0) // 300/100
        assertThat(formula("0142", listOf(0x36, 0xB0))).isWithin(0.001).of(14.0) // 14000/1000
        assertThat(formula("010E", listOf(0x80))).isEqualTo(0.0) // 128/2 - 64
        assertThat(formula("015E", listOf(0x00, 0x14))).isEqualTo(1.0) // 20 * 0.05
    }

    @Test
    fun moduleById_and_pidsForSet() {
        assertThat(VehicleCatalog.moduleById("ecm").id).isEqualTo("ecm")
        assertThat(VehicleCatalog.moduleById("unknown_xyz").id)
            .isEqualTo(VehicleCatalog.MODULES.first().id)
        assertThat(VehicleCatalog.pidsForSet("engine")).isNotEmpty()
        assertThat(VehicleCatalog.pidsForSet("abs")).isNotEmpty()
        assertThat(VehicleCatalog.pidsForSet("weird")).isEqualTo(VehicleCatalog.ENGINE_PIDS)
    }

    private fun defs(cmd: String) = VehicleCatalog.ENGINE_PIDS.filter { it.command == cmd }

    private fun named(cmd: String, part: String) =
        defs(cmd).first { it.name.contains(part, ignoreCase = true) }

    @Test
    fun enginePids_coverJ1979_withUniqueKeys() {
        val keys = VehicleCatalog.ENGINE_PIDS.map { it.key() }
        assertThat(keys).containsNoDuplicates()
        assertThat(VehicleCatalog.ENGINE_PIDS.size).isAtLeast(110)
        // команды повторяются только там, где один ответ даёт несколько датчиков
        val shared = VehicleCatalog.ENGINE_PIDS.groupBy { it.command }.filterValues { it.size > 1 }
        assertThat(shared.keys).containsAtLeast("0101", "0114", "0164")
    }

    @Test
    fun milAndDtcCount_sharePid0101() {
        val mil = named("0101", "MIL")
        val count = named("0101", "Ошибок")
        assertThat(mil.formula(listOf(0x82))).isEqualTo(1.0)
        assertThat(count.formula(listOf(0x82))).isEqualTo(2.0)
        assertThat(count.formula(listOf(0x00))).isEqualTo(0.0)
        assertThat(mil.hint).contains("0101")
    }

    @Test
    fun o2Sensor_oneCommandTwoValues() {
        val volt = named("0114", "напряжение")
        val trim = named("0114", "STFT")
        assertThat(volt.command).isEqualTo(trim.command)
        assertThat(volt.formula(listOf(0x80, 0x00))).isWithin(0.001).of(0.64)
        assertThat(trim.formula(listOf(0x80, 0x80))).isWithin(0.001).of(0.0)
    }

    @Test
    fun extendedFormulas_lambdaRailPressureOdometerEthanol() {
        assertThat(named("0124", "λ").formula(listOf(0x80, 0x00))).isWithin(0.0001).of(1.0)
        assertThat(formula("0122", listOf(0x0B, 0xB8))).isWithin(0.01).of(237.0)
        assertThat(formula("0123", listOf(0x0B, 0xB8))).isWithin(0.01).of(30000.0)
        assertThat(formula("01A6", listOf(0x00, 0x01, 0x86, 0xA0))).isWithin(0.001).of(10000.0)
        assertThat(formula("0150", listOf(0x64))).isEqualTo(1000.0)
        assertThat(formula("0152", listOf(0x80))).isWithin(0.1).of(50.2)
        assertThat(formula("0163", listOf(0x01, 0x2C))).isEqualTo(300.0)
    }

    @Test
    fun torqueAndO2Banks_useStatusBytes() {
        assertThat(named("0161", "запрос водителя").formula(listOf(0x7D))).isEqualTo(0.0)
        val torqueCurve = listOf(0x7D, 0x8C, 0xC8, 0x96, 0x64)
        assertThat(named("0164", "холостой ход").formula(torqueCurve)).isEqualTo(0.0)
        assertThat(named("0164", "точка 2").formula(torqueCurve)).isEqualTo(75.0)
        // 0113: банк 1 — младший полубайт, банк 2 — старший; считаем заявленные датчики
        assertThat(named("0113", "банк 1").formula(listOf(0x03))).isEqualTo(2.0)
        assertThat(named("0113", "банк 2").formula(listOf(0x30))).isEqualTo(2.0)
        assertThat(named("0113", "банк 1").formula(listOf(0x21))).isEqualTo(1.0)
        assertThat(named("0113", "банк 2").formula(listOf(0x21))).isEqualTo(1.0)
    }

    @Test
    fun fuelSystems_injectionTiming() {
        assertThat(named("0103", "система 1").formula(listOf(0x02, 0x00))).isEqualTo(2.0)
        assertThat(named("0103", "система 2").formula(listOf(0x02, 0x01))).isEqualTo(1.0)
        assertThat(formula("015D", listOf(0x80, 0x00))).isWithin(0.001).of(46.0)
    }

    @Test
    fun duplicateSensors_readFromOneFrame() {
        val mafA = named("0166", "датчик A")
        val mafB = named("0166", "датчик B")
        val frame = listOf(0x03, 0x01, 0x2C, 0x00, 0x64)
        assertThat(mafA.formula(frame)).isEqualTo(9.375)
        assertThat(mafB.formula(frame)).isEqualTo(3.125)
        assertThat(named("0167", "ОЖ 1").formula(listOf(0x03, 0x64, 0x50))).isEqualTo(60.0)
        assertThat(named("0167", "ОЖ 2").formula(listOf(0x03, 0x64, 0x50))).isEqualTo(40.0)
        assertThat(named("0168", "впуска 1").formula(listOf(0x03, 0x50, 0x3C))).isEqualTo(40.0)
    }
}
