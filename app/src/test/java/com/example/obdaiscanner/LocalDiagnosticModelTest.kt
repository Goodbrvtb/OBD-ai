package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalDiagnosticModelTest {

    private lateinit var model: LocalDiagnosticModel

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        model = LocalDiagnosticModel(app)
    }

    @Test
    fun infer_knownDtcs_haveHypotheses() {
        val result = model.infer(listOf("P0171", "P0420"), emptyMap())
        assertThat(result.topHypotheses).isNotEmpty()
        assertThat(result.overallConfidence).isGreaterThan(0)
        assertThat(result.dtcLines.any { it.contains("P0171") }).isTrue()
    }

    @Test
    fun infer_sensorRules_fire() {
        // LTFT high + lean-related: use values that trip abs_gt / gt rules if present
        val sensors = mapOf(
            "Обороты двигателя" to 900.0,
            "LTFT банк 1" to 25.0,
            "STFT банк 1" to 20.0
        )
        val result = model.infer(listOf("P0171"), sensors)
        assertThat(result.sensorLines).isNotEmpty()
        assertThat(result.topHypotheses).isNotEmpty()
    }

    @Test
    fun unknownDtc_doesNotCrash() {
        val result = model.infer(listOf("P9999"), emptyMap())
        assertThat(result.dtcLines.any { it.contains("P9999") }).isTrue()
        assertThat(model.describeDtc("P9999")).contains("P9999")
    }

    @Test
    fun psaDtc_hasRussianDecode() {
        assertThat(model.dtcTitle("P1435")).contains("FAP")
        assertThat(model.describeDtc("P1434")).contains("аддитив")
        assertThat(model.dtcTitle("P1351")).contains("катушк")
        assertThat(model.dtcTitle("P0489")).contains("EGR")
        assertThat(model.describeDtc("P9999")).contains("отсутствует")
    }

    @Test
    fun dtcTitle_fromModelOrFallback() {
        val title = model.dtcTitle("P0171")
        assertThat(title).isNotEmpty()
        assertThat(title).doesNotContain("отсутствует")
    }

    @Test
    fun cylinderRules_applyWhenNoDictionaryEntry() {
        assertThat(model.dtcTitle("P0305")).contains("цилиндр 5")
        assertThat(model.dtcTitle("P0205")).contains("форсунки цилиндра 5")
        assertThat(model.dtcSeverity("P0305")).isGreaterThan(0)
        assertThat(model.describeDtc("P0305")).contains("по структуре кода")
    }

    @Test
    fun dictionaryWins_overRulesAndOverlays() {
        // P0301 есть в диагностической модели — правило не должно её перекрывать
        assertThat(model.describeDtc("P0301")).doesNotContain("по структуре кода")
        // брендовое уточнение (VAG) приоритетнее общего словаря OBD-II
        assertThat(model.dtcTitle("P2293")).startsWith("VAG")
    }

    @Test
    fun genericDictionary_loaded() {
        assertThat(model.dtcTitle("P0103")).contains("MAF")
        assertThat(model.dtcSeverity("P0103")).isGreaterThan(0)
    }

    @Test
    fun codeWithoutDictionaryEntry_getsSectionHint() {
        assertThat(model.describeDtc("P0999")).contains("трансмиссия")
        assertThat(model.dtcTitle("P0999")).contains("нет расшифровки")
    }
}
