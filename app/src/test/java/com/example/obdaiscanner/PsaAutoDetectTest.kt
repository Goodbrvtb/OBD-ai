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
        assertThat(profiles).isNotEmpty()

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
    fun kwpOnlyEcu_selectsMode21Map() {
        val manager = ObdManager(FakePsaTransport(mapOf(
            "21FE" to "61FE4544433137",
            "21CB8001" to oemFrame("61CB")
        )))
        try {
            manager.connect()
            val result = PsaOemCatalog.selectProfile(app, manager)
            assertThat(result.identity.label).isEqualTo("EDC17")
            assertThat(result.identity.preferMode22).isFalse()
            assertThat(result.profile.id).isEqualTo("v")
            assertThat(result.profile.isMode21FapMap).isTrue()
            assertThat(result.score).isGreaterThan(3)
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

    /** Транспорт, отвечающий только на заданные команды; AT — «OK», остальное — NO DATA. */
    private class FakePsaTransport(private val answers: Map<String, String>) : ObdTransport {
        override var isConnected: Boolean = false
            private set
        private val rx = StringBuilder()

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
                cmd.startsWith("AT") -> "OK"
                else -> answers.entries
                    .firstOrNull { it.key.uppercase() == cmd }
                    ?.value ?: "NO DATA"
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
