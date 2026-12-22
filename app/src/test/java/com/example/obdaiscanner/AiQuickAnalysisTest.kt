package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Быстрый разбор (правила) отделён от глубокого анализа моделью. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AiQuickAnalysisTest {

    private fun pack(dtcs: List<String>, sensors: Map<String, Double>) = AiContextPrep.Pack(
        options = AiContextPrep.Options(
            includeDtcs = true,
            includeSensors = true,
            includeWorkLog = false,
            includeTrip = false
        ),
        dtcs = dtcs,
        pendingDtcs = emptyList(),
        milOn = dtcs.isNotEmpty(),
        milCount = dtcs.size,
        sensors = sensors,
        workLog = "",
        workLogLabel = "",
        preparedAtMs = 1L,
        notes = emptyList(),
        workLogSessionId = null
    )

    @Test
    fun quickReport_worksWithoutProviderAndMarksItself() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val ai = AiAnalyzer(app)
        // Провайдер по умолчанию — local_only, ключа нет: быстрый разбор всё равно работает.
        assertThat(ai.isRemoteEnabled()).isFalse()
        assertThat(ai.isOnDeviceEnabled()).isFalse()

        val report = ai.analyzeQuick(
            pack(listOf("P0171"), mapOf("Обороты двигателя" to 780.0, "MAP" to 32.0))
        )
        assertThat(report).startsWith("⚡ Быстрый разбор (правила OBD)")
        assertThat(report).contains("P0171")
    }

    @Test
    fun quickReport_emptyContext_stillReturnsRulesText() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val ai = AiAnalyzer(app)
        val report = ai.analyzeQuick(pack(emptyList(), emptyMap()))
        assertThat(report).startsWith("⚡ Быстрый разбор (правила OBD)")
        assertThat(report.length).isGreaterThan(20)
    }

    @Test
    fun cloudProvidersHidden_onlyLocalAvailable_staleCloudConfigFallsBack() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertThat(LlmProviders.available.map { it.id })
            .containsExactly("local_only", "ondevice_llm")

        val ai = AiAnalyzer(app)
        ai.saveRemoteConfig("groq", "llama-3.3-70b-versatile", "test-key", "")
        try {
            val cfg = ai.loadRemoteConfig()
            assertThat(cfg.provider.id).isEqualTo("local_only")
            assertThat(cfg.model).isEmpty()
            assertThat(ai.isRemoteEnabled()).isFalse()
        } finally {
            ai.saveRemoteConfig("local_only", "", "", "")
        }
    }
}
