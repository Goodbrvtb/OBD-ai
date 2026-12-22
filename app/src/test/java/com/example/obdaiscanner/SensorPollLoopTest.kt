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

    @Test
    fun options_summaryEveryCycles_survivesSecondaryConstructor() {
        // Сводка «цикл N — X из Y PID» должна попадать в лог и при вызове через
        // вторичный конструктор (без правки всех вызывающих).
        val defs = listOf(PidDef("010C", "RPM", "rpm", 2, PidDef.Decode.MODE01))
        val opts = SensorPollLoop.Options(
            owner = PollOwner.Sensors,
            defs = defs,
            timeoutMs = 500,
            pauseMs = 10,
            summaryEveryCycles = 5,
            isAlive = { false }
        )
        assertThat(opts.summaryEveryCycles).isEqualTo(5)
        assertThat(opts.keepaliveEveryCycles).isEqualTo(25)
    }

    @Test
    fun adaptiveFilter_skipsDeadPidAndRetriesPeriodically() {
        val rpm = PidDef("010C", "RPM", "rpm", 2, PidDef.Decode.MODE01)
        val speed = PidDef("010D", "Speed", "km/h", 1, PidDef.Decode.MODE01)
        val defs = listOf(rpm, speed)
        val filter = AdaptiveSensorFilter(skipAfter = 2, retryEvery = 3)

        assertThat(filter.filter(defs, 0)).containsExactly(rpm, speed).inOrder()
        filter.onBatch(defs, listOf(ObdManager.SensorReading(rpm, 1000.0)))
        assertThat(filter.filter(defs, 1)).containsExactly(rpm, speed).inOrder()
        filter.onBatch(defs, listOf(ObdManager.SensorReading(rpm, 1000.0)))
        assertThat(filter.missCount(speed)).isEqualTo(2)
        assertThat(filter.filter(defs, 2)).containsExactly(rpm)
        // на цикле повтора датчик пробуется снова
        assertThat(filter.filter(defs, 3)).containsExactly(rpm, speed).inOrder()
        filter.onBatch(defs, listOf(
            ObdManager.SensorReading(rpm, 1000.0),
            ObdManager.SensorReading(speed, 42.0)
        ))
        assertThat(filter.missCount(speed)).isEqualTo(0)
        assertThat(filter.filter(defs, 4)).containsExactly(rpm, speed).inOrder()
    }
}
