package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Чистые тесты CSV без Robolectric (Java 25 + Shadows.reset ломается). */
class TripRecorderTest {

    @Test
    fun csvEscape_quotesSpecial() {
        assertThat(TripRecorder.csvEscape("ok")).isEqualTo("ok")
        assertThat(TripRecorder.csvEscape("a,b")).isEqualTo("\"a,b\"")
        assertThat(TripRecorder.csvEscape("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"")
    }

    @Test
    fun splitCsvLine_handlesQuotes() {
        assertThat(TripRecorder.splitCsvLine("a,b,c")).containsExactly("a", "b", "c").inOrder()
        assertThat(TripRecorder.splitCsvLine("\"a,b\",c")).containsExactly("a,b", "c").inOrder()
    }

    @Test
    fun buildCsv_wideHeaderAndRows() {
        val rows = listOf(
            TripRecorder.Row(
                tMs = 1_000L,
                lat = 53.9,
                lon = 27.5,
                altM = 200.0,
                gpsSpeedKmh = 40.0,
                gpsAccM = 8f,
                sensors = mapOf("Обороты двигателя" to 800.0, "Скорость" to 0.0)
            ),
            TripRecorder.Row(
                tMs = 1_500L,
                lat = 53.901,
                lon = 27.501,
                altM = null,
                gpsSpeedKmh = 45.0,
                gpsAccM = null,
                sensors = mapOf("Обороты двигателя" to 1200.0, "Скорость" to 30.0)
            )
        )
        val csv = TripRecorder.buildCsv(
            rows = rows,
            columns = listOf("Обороты двигателя", "Скорость"),
            startedAt = 1_000L,
            endedAt = 2_000L,
            id = "t_test"
        )
        assertThat(csv).contains("t_ms,iso,lat,lon,alt_m,gps_kmh,gps_acc_m")
        assertThat(csv).contains("Обороты двигателя")
        assertThat(csv).contains("800.000")
        assertThat(csv).contains("1200.000")
        assertThat(csv).contains("53.900000")
    }

    @Test
    fun buildAiSummary_parsesGpsAndRanges() {
        val rows = listOf(
            TripRecorder.Row(
                tMs = 10_000L,
                lat = 53.900000,
                lon = 27.500000,
                altM = null,
                gpsSpeedKmh = 30.0,
                gpsAccM = 5f,
                sensors = mapOf("MAP" to 30.0)
            ),
            TripRecorder.Row(
                tMs = 40_000L,
                lat = 53.910000,
                lon = 27.510000,
                altM = null,
                gpsSpeedKmh = 90.0,
                gpsAccM = 5f,
                sensors = mapOf("MAP" to 80.0)
            )
        )
        val csv = TripRecorder.buildCsv(
            rows = rows,
            columns = listOf("MAP"),
            startedAt = 10_000L,
            endedAt = 40_000L,
            id = "t_sum"
        )
        // parse через публичный buildAiSummary требует TripInfo на диске —
        // проверяем, что CSV валиден для нашего парсера через split + наличие
        val lines = csv.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
        assertThat(lines.size).isEqualTo(3) // header + 2 rows
        val header = TripRecorder.splitCsvLine(lines.first())
        assertThat(header).contains("gps_kmh")
        assertThat(header).contains("MAP")
        val row2 = TripRecorder.splitCsvLine(lines[2])
        assertThat(row2[header.indexOf("gps_kmh")]).isEqualTo("90.0")
        assertThat(row2[header.indexOf("MAP")]).isEqualTo("80.000")
    }
}
