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
 * Регрессия: перебор OEM-каналов PSA не должен оставлять адаптер на чужом протоколе.
 *
 * В живом логе (`obd_debug_log (4).txt`) после неудачного PSA-перебора адаптер остался
 * в `ATSP5` на CAN-машине: `BUS INIT` → `?` → hardRecover → снова `ATSP5`, и так по кругу.
 * В итоге не работало ни PSA, ни обычный OBD.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PsaChannelSafetyTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PsaOemCatalog.ensureLoaded(app)
        PsaOemCatalog.resetSession()
        DebugLog.enabled = false
    }

    @After
    fun tearDown() {
        PsaOemCatalog.resetSession()
    }

    @Test
    fun candidates_onCanCar_neverIncludeKlLine() {
        val can = PsaChannels.candidates(category = 0, protocol = "6", deep = true)
        assertThat(can.map { it.id }).containsNoneIn(
            listOf("kwp-fast", "kwp-slow")
        )
        assertThat(can.first().isCan).isTrue()
        // Штатный OBD остаётся фолбэком
        assertThat(can.map { it.id }).containsAtLeast("obd-7df", "obd-7e0")
    }

    @Test
    fun candidates_onKlCar_neverIncludeCanChannels() {
        val kwp = PsaChannels.candidates(category = 0, protocol = "5", deep = true)
        assertThat(kwp.map { it.id }).containsNoneIn(
            listOf("can-6a8", "can-6a8-nofilter", "can-6a9")
        )
        assertThat(kwp.first().id).isEqualTo("kwp-fast")
    }

    @Test
    fun candidates_unknownProtocol_triesKlOnlyOnDeepSearch() {
        val normal = PsaChannels.candidates(category = 0, protocol = null)
        assertThat(normal.map { it.id }).containsNoneIn(listOf("kwp-fast", "kwp-slow"))
        val deep = PsaChannels.candidates(category = 0, protocol = null, deep = true)
        assertThat(deep.map { it.id }).containsAtLeast("kwp-fast", "kwp-slow")
    }

    @Test
    fun candidates_allowKwpOnCan_includesKwpEvenWhenCanLocked() {
        val list = PsaChannels.candidates(
            category = 0,
            protocol = "6",
            allowKwpOnCan = true
        )
        assertThat(list.map { it.id }).containsAtLeast("kwp-fast", "kwp-slow", "can-6a8")
    }

    @Test
    fun applyKlChannel_doesNotStealObdProtocol() {
        val transport = RecordingTransport(protocol = "6")
        val manager = ObdManager(transport)
        try {
            manager.connect()
            assertThat(manager.lockedProtocol).isEqualTo("6")

            manager.applyPsaChannel(PsaChannels.kwpFast())
            // Протокол OBD-шины не подменяется: PSA-канал — временный
            assertThat(manager.lockedProtocol).isEqualTo("6")

            manager.restoreObdBusAfterPsa()
            assertThat(manager.psaChannel).isNull()
            assertThat(transport.commands.last { it.startsWith("ATSP") }).isEqualTo("ATSP6")
            assertThat(manager.lockedProtocol).isEqualTo("6")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun silentIdentify_leavesAdapterOnObdAddressing() {
        val transport = RecordingTransport(protocol = "6")
        val manager = ObdManager(transport)
        try {
            manager.connect()
            val identity = PsaOemCatalog.identifyEcu(manager, reuseRecent = false)

            assertThat(identity.isKnown).isFalse()
            assertThat(manager.psaChannel).isNull()
            assertThat(transport.commands).doesNotContain("ATSP5")
            assertThat(transport.commands).doesNotContain("ATSP4")
            assertThat(transport.commands.last { it.startsWith("ATSP") }).isEqualTo("ATSP6")
            assertThat(PsaOemCatalog.activeChannel.isObd).isTrue()
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun prepareActiveBus_onObdChannel_isNoOp() {
        val transport = RecordingTransport(protocol = "6")
        val manager = ObdManager(transport)
        try {
            manager.connect()
            PsaOemCatalog.identifyEcu(manager, reuseRecent = false)
            val before = transport.commands.size
            // Цикл опроса дёргает prepare каждую итерацию — на OBD-канале он молчит
            repeat(3) { PsaOemCatalog.prepareActiveBus(manager) }
            assertThat(transport.commands.size).isEqualTo(before)
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun busInitResponse_countsAsWedgeNotData() {
        val manager = ObdManager(RecordingTransport(protocol = "6"))
        assertThat(manager.containsWedgeToken("BUSINIT:")).isTrue()
        assertThat(manager.containsWedgeToken("BUS INIT: ...ERROR")).isTrue()
        assertThat(manager.containsWedgeToken("STOPPED")).isTrue()
        assertThat(manager.containsWedgeToken("41 0C 1A F8")).isFalse()
        assertThat(manager.containsWedgeToken("NO DATA")).isFalse()
        // В лог уходит причина, а не только «нет данных»
        assertThat(manager.wedgeToken("BUSINIT:")).isEqualTo("BUSINIT")
        assertThat(manager.wedgeToken("STOPPED?")).isEqualTo("STOPPED")
        assertThat(manager.wedgeToken("41 0C 1A F8")).isNull()
    }

    @Test
    fun busInit_isLoggedWithReason() {
        DebugLog.enabled = true
        DebugLog.clear()
        val transport = RecordingTransport(protocol = "6", dataAnswer = "BUSINIT:")
        val manager = ObdManager(transport)
        try {
            manager.connect()
            DebugLog.clear()
            manager.sendCommand("0100")
            val log = DebugLog.snapshot()
            assertThat(log).contains("шина: «BUSINIT» на 0100")
            assertThat(log).contains("это не «нет данных»")
        } finally {
            DebugLog.enabled = false
            manager.disconnect()
        }
    }

    /**
     * Адаптер-эмулятор: `AT*` → OK (ATDPN — заданный протокол), PID/OEM — NO DATA.
     * Записывает все отправленные команды, чтобы проверять, что ушло на шину.
     */
    private class RecordingTransport(
        private val protocol: String,
        private val dataAnswer: String = "NO DATA"
    ) : ObdTransport {
        val commands = mutableListOf<String>()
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
            commands += cmd
            val body = when {
                cmd.startsWith("ATSH") -> {
                    header = cmd.removePrefix("ATSH")
                    "OK"
                }
                cmd == "ATDPN" -> protocol
                cmd == "ATDP" -> "ISO 15765-4 (CAN 11/500)"
                cmd == "ATRV" -> "12.4V"
                cmd == "ATI" -> "ELM327 v1.5"
                cmd.startsWith("AT") -> "OK"
                else -> dataAnswer
            }
            rx.append(body).append("\r>")
        }

        override fun read(buffer: ByteArray, timeoutMs: Long): Int {
            if (rx.isEmpty()) return 0
            val n = minOf(buffer.size, rx.length)
            for (i in 0 until n) buffer[i] = rx[i].code.toByte()
            rx.delete(0, n)
            return n
        }
    }
}
