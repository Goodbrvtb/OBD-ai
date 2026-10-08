package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SensorPollLoopTest {

    @Test
    fun uniqueCommands_preserveOrderAndDedupe() {
        val a = PidDef("010C", "RPM", "rpm", 2, PidDef.Decode.MODE01)
        val b = PidDef("21CB8001", "ΔP", "mbar", 2, PidDef.Decode.MODE21, hexStart = 36, hexEnd = 40)
        val c = PidDef("21CB8001", "Temp", "°C", 2, PidDef.Decode.MODE21, hexStart = 56, hexEnd = 60)
        val d = PidDef("010D", "Speed", "km/h", 1, PidDef.Decode.MODE01)
        val cmds = linkedMapOf<String, MutableList<PidDef>>()
        listOf(a, b, c, d).forEach { cmds.getOrPut(it.command.uppercase()) { mutableListOf() }.add(it) }
        assertThat(cmds.keys.toList()).containsExactly("010C", "21CB8001", "010D").inOrder()
        assertThat(cmds["21CB8001"]).hasSize(2)
    }

    @Test
    fun options_fixedDefs_delegateToCycle() {
        val defs = listOf(
            PidDef("010C", "RPM", "rpm", 2, PidDef.Decode.MODE01)
        )
        val opts = SensorPollLoop.Options(
            owner = PollOwner.Sensors,
            defs = defs,
            timeoutMs = 500,
            pauseMs = 10,
            isAlive = { false }
        )
        assertThat(opts.defsForCycle(0)).isEqualTo(defs)
        assertThat(opts.defsForCycle(99)).isEqualTo(defs)
    }
}
