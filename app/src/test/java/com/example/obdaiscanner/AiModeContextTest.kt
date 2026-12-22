package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.obdaiscanner.transport.DemoTransport
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AiModeContextTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        DebugLog.enabled = false
        ObdSession.disconnect()
        ObdSession.universalSession = false
        ObdSession.brandId = "generic"
        ObdSession.profileLabel = "—"
        ObdSession.vin = null
        ObdSession.lastDtcs = emptyList()
        ObdSession.lastPendingDtcs = emptyList()
        ObdSession.lastPermanentDtcs = emptyList()
        ObdSession.milOn = false
        ObdSession.milCount = 0
    }

    @After
    fun tearDown() {
        ObdSession.disconnect()
        ObdSession.universalSession = false
    }

    @Test
    fun reportAndContext_areStoredSeparatelyForEachMode() {
        val options = AiContextPrep.Options(includeDtcs = true, includeSensors = true, includeWorkLog = false)
        val obdPack = pack(options, "OBD")
        val univPack = pack(options, "UNIVERSAL")
        val psaPack = pack(options, "PSA")

        ObdSession.setAiReport(AiMode.OBD, "report-obd")
        ObdSession.setAiReport(AiMode.UNIVERSAL, "report-universal")
        ObdSession.setAiReport(AiMode.PSA, "report-psa")
        ObdSession.setAiPrepared(AiMode.OBD, obdPack)
        ObdSession.setAiPrepared(AiMode.UNIVERSAL, univPack)
        ObdSession.setAiPrepared(AiMode.PSA, psaPack)

        assertThat(ObdSession.aiReport(AiMode.OBD)).isEqualTo("report-obd")
        assertThat(ObdSession.aiReport(AiMode.UNIVERSAL)).isEqualTo("report-universal")
        assertThat(ObdSession.aiReport(AiMode.PSA)).isEqualTo("report-psa")
        assertThat(ObdSession.aiPrepared(AiMode.OBD)?.notes).containsExactly("OBD")
        assertThat(ObdSession.aiPrepared(AiMode.UNIVERSAL)?.notes).containsExactly("UNIVERSAL")
        assertThat(ObdSession.aiPrepared(AiMode.PSA)?.notes).containsExactly("PSA")
    }

    @Test
    fun prepareUniversal_readsConfirmedSensorsAndDtcSnapshot() {
        ObdSession.universalSession = true
        val manager = ObdManager(DemoTransport())
        manager.connect()
        try {
            manager.prepareUniversalMode()
            val pack = AiContextPrep.prepareUniversal(
                obd = manager,
                options = AiContextPrep.Options(
                    includeDtcs = true,
                    includeSensors = true,
                    includeWorkLog = false
                ),
                workLogSession = null
            )

            assertThat(pack.sensors).isNotEmpty()
            assertThat(pack.dtcs).containsAtLeast("P0171", "P0300", "P0420")
            assertThat(pack.permanentDtcs).contains("P0171")
            assertThat(pack.notes.joinToString("\n")).contains("Универсальный скан")
            assertThat(pack.notes.joinToString("\n")).contains("03/07/0A")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun prepareForMode_doesNotLeakAnotherModeSessionData() {
        ObdSession.universalSession = true
        ObdSession.lastDtcs = listOf("P0171")
        ObdSession.lastPendingDtcs = listOf("P0300")
        ObdSession.lastPermanentDtcs = listOf("P0420")
        ObdSession.milOn = true
        ObdSession.milCount = 3
        ObdSession.putSensor("Обороты двигателя", 850.0, "RPM")

        val options = AiContextPrep.Options(
            includeDtcs = true,
            includeSensors = true,
            includeWorkLog = false
        )
        val obdPack = AiContextPrep.prepareForMode(
            mode = AiMode.OBD,
            obd = null,
            options = options,
            workLogSession = null
        )
        assertThat(obdPack.dtcs).isEmpty()
        assertThat(obdPack.permanentDtcs).isEmpty()
        assertThat(obdPack.sensors).isEmpty()
        assertThat(obdPack.notes.joinToString("\n")).contains("Активный режим: Универсальный")

        // Срез без подготовленного контекста тоже не берёт чужие данные сессии.
        val obdSlice = AiContextPrep.sliceForAnalysis(
            options = options,
            prepared = null,
            workLogSession = null,
            mode = AiMode.OBD
        )
        assertThat(obdSlice.dtcs).isEmpty()
        assertThat(obdSlice.sensors).isEmpty()

        val univSlice = AiContextPrep.sliceForAnalysis(
            options = options,
            prepared = null,
            workLogSession = null,
            mode = AiMode.UNIVERSAL
        )
        assertThat(univSlice.dtcs).contains("P0171")
        assertThat(univSlice.sensors).containsKey("Обороты двигателя")
    }

    @Test
    fun prompt_includesPermanentDtcs() {
        val pack = AiContextPrep.Pack(
            options = AiContextPrep.Options(
                includeDtcs = true,
                includeSensors = false,
                includeWorkLog = false
            ),
            dtcs = listOf("P0171"),
            pendingDtcs = emptyList(),
            milOn = true,
            milCount = 1,
            sensors = emptyMap(),
            workLog = "",
            workLogLabel = "",
            preparedAtMs = 1L,
            notes = emptyList(),
            permanentDtcs = listOf("P0420")
        )
        val prompt = AiPromptBuilder.buildFromPack(pack)
        assertThat(prompt.user).contains("DTC постоянные (0A): P0420")
    }

    private fun pack(options: AiContextPrep.Options, note: String) = AiContextPrep.Pack(
        options = options,
        dtcs = emptyList(),
        pendingDtcs = emptyList(),
        milOn = false,
        milCount = 0,
        sensors = emptyMap(),
        workLog = "",
        workLogLabel = "",
        preparedAtMs = 1L,
        notes = listOf(note)
    )
}
