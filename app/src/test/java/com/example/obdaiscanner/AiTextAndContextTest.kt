package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AiTextAndContextTest {

    @Test
    fun aiText_clean_removesThinkBlocks() {
        val raw = "hello <think>secret reasoning</think> world"
        assertThat(AiText.clean(raw)).isEqualTo("hello  world")

        val truncated = "before <think>unclosed"
        assertThat(AiText.clean(truncated)).isEqualTo("before")
    }

    @Test
    fun truncateLog_keepsTail() {
        val long = "A".repeat(100)
        val out = AiContextPrep.truncateLog(long, maxChars = 20)
        assertThat(out).startsWith("…(начало лога обрезано)…")
        assertThat(out).endsWith("A".repeat(20))
    }

    @Test
    fun sliceForAnalysis_respectsFlags() {
        val prepared = AiContextPrep.Pack(
            options = AiContextPrep.Options(
                includeDtcs = true,
                includeSensors = true,
                includeWorkLog = true
            ),
            dtcs = listOf("P0171"),
            pendingDtcs = listOf("P0171"),
            milOn = true,
            milCount = 1,
            sensors = mapOf("Обороты двигателя" to 800.0, "MAP" to 35.0),
            workLog = "line1\nline2",
            workLogLabel = "test",
            preparedAtMs = 1L,
            notes = emptyList(),
            workLogSessionId = "s_test"
        )

        val dtcOnly = AiContextPrep.sliceForAnalysis(
            AiContextPrep.Options(includeDtcs = true, includeSensors = false, includeWorkLog = false),
            prepared,
            workLogSession = null
        )
        assertThat(dtcOnly.dtcs).containsExactly("P0171")
        assertThat(dtcOnly.sensors).isEmpty()
        assertThat(dtcOnly.workLog).isEmpty()

        val sensorsOnly = AiContextPrep.sliceForAnalysis(
            AiContextPrep.Options(includeDtcs = false, includeSensors = true, includeWorkLog = false),
            prepared,
            workLogSession = null
        )
        assertThat(sensorsOnly.dtcs).isEmpty()
        assertThat(sensorsOnly.sensors).hasSize(2)
    }

    @Test
    fun prepare_frozenLog_whenLogIsBeingWritten() {
        val pack = AiContextPrep.prepare(
            obd = null,
            options = AiContextPrep.Options(
                includeDtcs = true,
                includeSensors = true,
                includeWorkLog = true
            ),
            workLogSession = null,
            frozenWorkLog = Triple("строка снимка", "сейчас", "s_click"),
            useSessionCache = true
        )
        assertThat(pack.workLog).isEqualTo("строка снимка")
        assertThat(pack.workLogSessionId).isEqualTo("s_click")
        val notes = pack.notes.joinToString("\n")
        assertThat(notes).contains("момент нажатия")
        assertThat(notes).contains("Лог зафиксирован на момент нажатия")
    }

    @Test
    fun psaOemCatalog_fallbackSensors() {
        val sensors = PsaOemCatalog.allSensors()
        assertThat(sensors).isNotEmpty()
        assertThat(sensors.map { it.name }.toSet().size).isEqualTo(sensors.size)
        assertThat(sensors.any { it.command.startsWith("21") || it.command.startsWith("01") }).isTrue()
    }
}
