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
}
