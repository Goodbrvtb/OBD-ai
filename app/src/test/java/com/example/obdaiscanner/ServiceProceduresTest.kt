package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ServiceProceduresTest {

    @Test
    fun forModule_genericEcm_hasDiagnostics() {
        val procs = ServiceProcedures.forModule("ecm", "generic")
        assertThat(procs.map { it.id }).containsAtLeast("freeze_frame", "readiness", "mode06")
        // VAZ-only adaptations must not appear for generic
        assertThat(procs.none { it.action == ServiceAction.RESET_THROTTLE_ADAPT }).isTrue()
        assertThat(procs.none { it.action == ServiceAction.RESET_FUEL_TRIM }).isTrue()
        assertThat(procs.none { it.action == ServiceAction.ACTUATOR }).isTrue()
    }

    @Test
    fun forModule_vazEcm_includesAdaptations() {
        val procs = ServiceProcedures.forModule("ecm", "vaz")
        assertThat(procs.any { it.action == ServiceAction.RESET_THROTTLE_ADAPT }).isTrue()
        assertThat(procs.any { it.action == ServiceAction.RESET_FUEL_TRIM }).isTrue()
        assertThat(procs.map { it.id }).containsAtLeast(
            "vaz_act_fan", "vaz_act_pump", "vaz_act_purge", "vaz_act_mil"
        )
        assertThat(procs.none { it.id.startsWith("psa_act_") }).isTrue()
        val fan = procs.first { it.id == "vaz_act_fan" }
        assertThat(fan.needsConfirm).isTrue()
        assertThat(fan.startCommands).isNotEmpty()
        assertThat(fan.stopCommands).isNotEmpty()
    }

    @Test
    fun forModule_psaEcm_hasActuators_notVaz() {
        val procs = ServiceProcedures.forModule("ecm", "psa")
        assertThat(procs.map { it.id }).containsAtLeast(
            "psa_act_fan", "psa_act_egr", "psa_act_purge", "psa_act_pump"
        )
        assertThat(procs.none { it.id.startsWith("vaz_act_") }).isTrue()
        assertThat(procs.none { it.action == ServiceAction.RESET_THROTTLE_ADAPT }).isTrue()
    }

    @Test
    fun actuators_onlyOnEcm_notBroadcast() {
        val broadcast = ServiceProcedures.forModule("broadcast", "vaz")
        assertThat(broadcast.none { it.action == ServiceAction.ACTUATOR }).isTrue()
    }

    @Test
    fun forModule_abs_differentSet() {
        val abs = ServiceProcedures.forModule("abs", "vaz")
        val ecm = ServiceProcedures.forModule("ecm", "vaz")
        assertThat(abs.map { it.id }.toSet()).isNotEqualTo(ecm.map { it.id }.toSet())
        assertThat(abs.any { it.action == ServiceAction.ABS_SERVICE_INFO }).isTrue()
        assertThat(abs.none { it.id == "freeze_frame" }).isTrue()
    }

    @Test
    fun categories_unique() {
        val procs = ServiceProcedures.forModule("ecm", "vaz")
        val cats = ServiceProcedures.categories(procs)
        assertThat(cats).containsNoDuplicates()
        assertThat(cats).isNotEmpty()
    }
}
