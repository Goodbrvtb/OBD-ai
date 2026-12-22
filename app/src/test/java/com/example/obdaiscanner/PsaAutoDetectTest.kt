package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.obdaiscanner.transport.ObdTransport
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Автоопределение PSA на реальном каталоге (assets/psa_oem_catalog.json):
 * план проб, выбор карты по ответам, кэш и fallback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PsaAutoDetectTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        DebugLog.enabled = false
        PsaOemCatalog.ensureLoaded(app)
        PsaOemCatalog.resetSession()
    }

    @After
    fun tearDown() {
        PsaOemCatalog.resetSession()
    }

    @Test
    fun realCatalog_probePlan_coversBothFamilies() {
        val profiles = PsaOemCatalog.profileList(app)
        assertThat(profiles.size).isAtLeast(64)
        assertThat(profiles.sumOf { it.pids.size }).isAtLeast(2300)
        assertThat(profiles.all { it.ecu.isNotBlank() }).isTrue()

        val kwp = PsaOemCatalog.buildProbePlan(
            profiles,
            identity = identityOf("DCM62", "DCM", "21FE"),
            maxCommands = 12
        )
        assertThat(kwp.size).isAtMost(12)
        assertThat(kwp).containsNoDuplicates()
        assertThat(kwp.any { it.startsWith("21") }).isTrue()

        val uds = PsaOemCatalog.buildProbePlan(
            profiles,
            identity = identityOf("EDC17C10", "EDC17", "22F080"),
            maxCommands = 12
        )
        assertThat(uds.size).isAtMost(12)
        assertThat(uds.first().startsWith("22")).isTrue()
        // Даже для UDS-ответа в план попадают KWP-карты: ЭБУ мог ответить 22F080,
        // но DPF-карта у него Mode 21.
        assertThat(uds.any { it.startsWith("21") }).isTrue()
    }

    @Test
    fun recoTable_resolvesIdentityNumberAndName() {
        // 0x660772 → EDC17C10 по таблице reco.crr; имя тоже даёт карту.
        val byNumber = PsaOemCatalog.EcuIdentity(
            label = "9678234280", family = "UNKNOWN", sourceCmd = "21FE",
            rawByCmd = emptyMap(), preferMode22 = false, identityNumber = 0x660772
        )
        assertThat(PsaOemCatalog.profileIdForIdentity(byNumber)).isEqualTo("edc17c10")

        val byName = identityOf("EDC17C10", "EDC17", "22F080")
        assertThat(PsaOemCatalog.profileIdForIdentity(byName)).isEqualTo("edc17c10")

        val unknown = identityOf("ZZZ", "UNKNOWN", "21FE")
        assertThat(PsaOemCatalog.profileIdForIdentity(unknown)).isNull()
    }

    @Test
    fun recoLookup_winsOverProbing() {
        val manager = ObdManager(FakePsaTransport(emptyMap()))
        try {
            manager.connect()
            val identity = PsaOemCatalog.EcuIdentity(
                label = "9678234280", family = "UNKNOWN", sourceCmd = "21FE",
                rawByCmd = emptyMap(), preferMode22 = false, identityNumber = 0x660772
            )
            val (profile, _) = PsaOemCatalog.autoSelectProfileScored(app, manager, identity)
            assertThat(profile.id).isEqualTo("edc17c10")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun kwpOnlyEcu_selectsMapThatAnswered() {
        val manager = ObdManager(FakePsaTransport(mapOf(
            "21FE" to "61FE4544433137",
            "21CB8001" to oemFrame("61CB")
        )))
        try {
            manager.connect()
            val result = PsaOemCatalog.selectProfile(app, manager)
            assertThat(result.identity.label).isEqualTo("EDC17")
            assertThat(result.identity.preferMode22).isFalse()
            assertThat(result.profile.isMode21Map).isTrue()
            assertThat(result.profile.pids.any { it.command == "21CB8001" }).isTrue()
            assertThat(result.score).isGreaterThan(3)
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun physicalOnlyEcu_retriesOn7E0() {
        // Блок отвечает только на физический адрес: и identify, и проба должны уйти на 7E0.
        val manager = ObdManager(FakePsaTransport(mapOf(
            "7E0|21FE" to "61FE4544433137",
            "7E0|21CB8001" to oemFrame("61CB")
        )))
        try {
            manager.connect()
            val result = PsaOemCatalog.selectProfile(app, manager)
            assertThat(result.identity.label).isEqualTo("EDC17")
            assertThat(result.profile.isMode21Map).isTrue()
            assertThat(PsaOemCatalog.busHeader).isEqualTo("7E0")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun psaOffer_skippedWhenBrandChosenExplicitly() {
        // Марка PSA выбрана на экране «Подключение» — предлагать уход в универсальный
        // (авто) режим не нужно, окно PSA открывается сразу.
        assertThat(PsaOemCatalog.isPsaBrandChosen("psa")).isTrue()
        assertThat(PsaOemCatalog.isPsaBrandChosen("PSA")).isTrue()
        assertThat(PsaOemCatalog.needsPsaOffer("psa")).isFalse()

        // PSA найден по VIN при «Универсальный (OBD-II)» — спросить уместно.
        assertThat(PsaOemCatalog.isPsaBrandChosen("generic")).isFalse()
        assertThat(PsaOemCatalog.needsPsaOffer("generic")).isTrue()
        assertThat(PsaOemCatalog.needsPsaOffer(null)).isTrue()
    }

    @Test
    fun canPsaEcu_answersOn6A8Channel() {
        // C4 Picasso 2007 (PF2, CAN): OEM-сервисы живут на 6A8/665, а не на 7DF/7E0 —
        // раньше проба уходила на OBD-адреса и получала NODATA (см. obd_debug_log).
        val manager = ObdManager(FakePsaTransport(mapOf(
            "6A8|21FE" to "61FE4544433137",
            "6A8|21CB8001" to oemFrame("61CB")
        )))
        try {
            manager.connect()
            val result = PsaOemCatalog.selectProfile(app, manager)
            assertThat(result.identity.label).isEqualTo("EDC17")
            assertThat(result.profile.pids.any { it.command == "21CB8001" }).isTrue()
            assertThat(PsaOemCatalog.busHeader).isEqualTo("6A8")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun blindPlan_startsWithCommonEngineCommands() {
        // Слепой поиск (identity неизвестна): частые команды PSA идут первыми,
        // иначе бюджет проб уходит на редкие команды других карт.
        val profiles = PsaOemCatalog.profileList(app)
        val plan = PsaOemCatalog.buildProbePlan(
            profiles,
            identity = PsaOemCatalog.EcuIdentity.EMPTY,
            maxCommands = 16
        )
        assertThat(plan.take(6)).containsExactly(
            "21C08001", "21C18001", "21C28001", "21C38001", "21C48001", "21C58001"
        )
    }

    @Test
    fun elmMultiframe_isFlattened() {
        val manager = ObdManager(FakePsaTransport(emptyMap()))
        val raw = "014\n0: 61 C0 80 01 12 34 56 78\n1: 9A BC DE F0\n"
        assertThat(manager.stripElmFraming(raw)).isEqualTo(
            "61 C0 80 01 12 34 56 78\n9A BC DE F0"
        )
        // Однокадровый ответ не трогаем
        assertThat(manager.stripElmFraming("41 0C 1A F8")).isEqualTo("41 0C 1A F8")
    }

    @Test
    fun deepProbe_reportsAnsweringCommand() {
        val manager = ObdManager(FakePsaTransport(mapOf("21C08001" to oemFrame("61C0"))))
        try {
            manager.connect()
            val deep = PsaOemCatalog.deepProbe(manager, timeoutMs = 200, budgetMs = 10_000)
            assertThat(deep.answered.map { it.first }).contains("21C08001")
            assertThat(deep.total).isAtLeast(100)
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun repeatedDetect_usesIdentityCache() {
        val manager = ObdManager(FakePsaTransport(mapOf(
            "21FE" to "61FE4544433137",
            "21CB8001" to oemFrame("61CB")
        )))
        try {
            manager.connect()
            val first = PsaOemCatalog.selectProfile(app, manager)
            val second = PsaOemCatalog.selectProfile(app, manager)
            assertThat(second.profile.id).isEqualTo(first.profile.id)
            assertThat(second.identity.label).isEqualTo(first.identity.label)
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun silentEcu_fallsBackToWidestMode21Map() {
        val manager = ObdManager(FakePsaTransport(emptyMap()))
        try {
            manager.connect()
            val result = PsaOemCatalog.selectProfile(app, manager)
            assertThat(result.identity.isKnown).isFalse()
            assertThat(result.profile.id).isEqualTo("v")
        } finally {
            manager.disconnect()
        }
    }

    private fun identityOf(label: String, family: String, cmd: String) =
        PsaOemCatalog.EcuIdentity(
            label = label,
            family = family,
            sourceCmd = cmd,
            rawByCmd = emptyMap(),
            preferMode22 = cmd.startsWith("22")
        )

    /** Кадр как у FAP: маркер + 96 символов данных с «живыми» полями. */
    private fun oemFrame(marker: String): String {
        val chars = CharArray(96) { '0' }
        marker.forEachIndexed { i, ch -> chars[i] = ch }
        fun put(start: Int, hex: String) {
            hex.forEachIndexed { i, ch -> if (start + i in chars.indices) chars[start + i] = ch }
        }
        put(24, "0BB8")
        put(28, "1E")
        put(36, "0032")
        put(40, "05DC")
        put(44, "0320")
        put(48, "0014")
        put(56, "012C")
        put(61, "1")
        put(62, "01F4")
        put(66, "0258")
        put(74, "00C350")
        return String(chars)
    }

    /** Транспорт, отвечающий только на заданные команды; AT — «OK», остальное — NO DATA.
     *  Ключ ответа: "команда" или "ЗАГОЛОВОК|команда" (эмуляция физического адреса). */
    private class FakePsaTransport(private val answers: Map<String, String>) : ObdTransport {
        override var isConnected: Boolean = false
            private set
        private val rx = StringBuilder()
        private var header = "7DF"

        override fun connect() {
            isConnected = true
        }

        override fun disconnect() {
            isConnected = false
            rx.setLength(0)
        }

        override fun write(data: ByteArray) {
            val cmd = String(data, Charsets.US_ASCII).trim().uppercase()
            val body = when {
                cmd.startsWith("ATSH") -> {
                    header = cmd.removePrefix("ATSH")
                    "OK"
                }
                cmd.startsWith("AT") -> "OK"
                else -> answers["$header|$cmd"] ?: answers[cmd] ?: "NO DATA"
            }
            rx.append(body).append("\r>")
        }

        override fun read(buffer: ByteArray, timeoutMs: Long): Int {
            if (rx.isEmpty()) {
                Thread.sleep(timeoutMs.coerceAtMost(20))
                return 0
            }
            val n = minOf(buffer.size, rx.length)
            for (i in 0 until n) buffer[i] = rx[i].code.toByte()
            rx.delete(0, n)
            return n
        }
    }
}
