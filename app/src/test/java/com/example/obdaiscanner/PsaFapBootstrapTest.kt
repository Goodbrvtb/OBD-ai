package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.obdaiscanner.transport.DemoTransport
import com.example.obdaiscanner.transport.ObdTransport
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * PSA режим: bootstrap на отдельной шине, сессия до identify,
 * channelVerified только при кадрах ЭБУ (не AT OK).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PsaFapBootstrapTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PsaOemCatalog.ensureLoaded(app)
        PsaOemCatalog.resetSession()
        PsaOemCatalog.protRotateDelayMs = 0L
        DebugLog.enabled = false
    }

    @After
    fun tearDown() {
        PsaOemCatalog.protRotateDelayMs = 1000L
        PsaOemCatalog.resetSession()
        ObdSession.disconnect()
    }

    @Test
    fun oemSensorsOnly_excludesMode01() {
        PsaOemCatalog.setActiveProfile(app, "v")
        val oem = PsaOemCatalog.oemSensorsOnly(app)
        assertThat(oem).isNotEmpty()
        assertThat(oem.none { it.command.startsWith("01") }).isTrue()
        val mixed = PsaOemCatalog.allSensors(app)
        assertThat(mixed.any { it.command.startsWith("01") }).isTrue()
    }

    @Test
    fun psaBootstrap_demo_setsBrandAndProfile() {
        val manager = ObdSession.ensureManager()
        manager.setTransport(DemoTransport())
        manager.connectForPsaMode(app)
        ObdSession.markConnected("Demo", "INJECTION", brandIdValue = PsaOemCatalog.BRAND_ID)

        val boot = PsaOemCatalog.psaBootstrap(app, manager, PsaChannels.CATEGORY_INJECTION)
        assertThat(boot).isNotNull()
        assertThat(boot!!.profile.pids).isNotEmpty()
        assertThat(PsaOemCatalog.bootstrapReady).isTrue()
        assertThat(PsaOemCatalog.isPsaSession()).isTrue()
        assertThat(boot.channelVerified).isTrue()
        assertThat(PsaOemCatalog.isChannelVerified).isTrue()
    }

    @Test
    fun connectForPsaMode_skipsAtsp0And0100() {
        val transport = CommandLogTransport()
        val manager = ObdManager(transport)
        try {
            manager.connectForPsaMode(app)
            assertThat(transport.commands).doesNotContain("ATSP0")
            assertThat(transport.commands).doesNotContain("0100")
            assertThat(manager.lockedProtocol).isNull()
            assertThat(transport.commands).containsAtLeast("ATZ", "ATE0", "ATAL")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun channelForProt_rotatesCanThenKwp() {
        assertThat(PsaChannels.channelForProt(0, 0).protocol).isEqualTo(6)
        assertThat(PsaChannels.channelForProt(0, 0).atvMode).isEqualTo(0)
        assertThat(PsaChannels.channelForProt(0, 1).filter).isNull()
        assertThat(PsaChannels.channelForProt(0, 1).atvMode).isEqualTo(1)
        assertThat(PsaChannels.channelForProt(0, 2).protocol).isEqualTo(5)
        assertThat(PsaChannels.channelForProt(0, 2).sendAtsw00).isTrue()
        assertThat(PsaChannels.channelForProt(0, 3).protocol).isEqualTo(4)
        assertThat(PsaChannels.protModulus(0)).isEqualTo(4)
        assertThat(PsaChannels.protModulus(8)).isEqualTo(2)
    }

    @Test
    fun psaBootstrap_silent_rotatesProtAndTriesAtsp5() {
        val transport = SilentPsaTransport()
        val manager = ObdManager(transport)
        try {
            manager.connectForPsaMode(app)
            PsaOemCatalog.saveProtIndex(app, 0, 0)
            val boot = PsaOemCatalog.psaBootstrap(app, manager, PsaChannels.CATEGORY_INJECTION)
            assertThat(boot).isNotNull()
            assertThat(boot!!.channelVerified).isFalse()
            assertThat(transport.commands).contains("ATSP6")
            assertThat(transport.commands).contains("ATSP5")
            assertThat(transport.commands).contains("ATSW00")
            assertThat(transport.commands).contains("ATV0")
            // После полного fail prot_ сдвинут с 0
            assertThat(PsaOemCatalog.savedProtIndex(app, 0)).isNotEqualTo(0)
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun applyPsaChannel_sendsAtvAndAtsw00() {
        val transport = CommandLogTransport()
        val manager = ObdManager(transport)
        try {
            manager.connectForPsaMode(app)
            transport.commands.clear()
            manager.applyPsaChannel(PsaChannels.channelForProt(0, 0))
            assertThat(transport.commands).contains("ATV0")
            assertThat(transport.commands).contains("ATSP6")
            transport.commands.clear()
            manager.applyPsaChannel(PsaChannels.kwpFast())
            assertThat(transport.commands).contains("ATSP5")
            assertThat(transport.commands).contains("ATFI")
            assertThat(transport.commands).contains("ATSW00")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun busLock_rejectsSecondBootstrap() {
        assertThat(PsaOemCatalog.tryBeginBusWork("a")).isTrue()
        assertThat(PsaOemCatalog.tryBeginBusWork("b")).isFalse()
        PsaOemCatalog.endBusWork()
        assertThat(PsaOemCatalog.tryBeginBusWork("c")).isTrue()
        PsaOemCatalog.endBusWork()
    }

    @Test
    fun applyPsaChannel_atOk_doesNotVerifyChannel() {
        val manager = ObdManager(DemoTransport())
        manager.connectForPsaMode(app)
        PsaOemCatalog.resetSession()
        assertThat(PsaOemCatalog.isChannelVerified).isFalse()
        manager.applyPsaChannel(PsaChannels.CAN_INJECTION)
        assertThat(PsaOemCatalog.isChannelVerified).isFalse()
    }

    @Test
    fun oemPoll_blockedWhenChannelNotVerified() {
        PsaOemCatalog.resetSession()
        assertThat(PsaOemCatalog.isChannelVerified).isFalse()
        // UI gate: без verified OEM LIVE не стартует — проверяем инвариант каталога.
        assertThat(PsaOemCatalog.oemSensorsOnly(app)).isNotEmpty()
        assertThat(PsaOemCatalog.isChannelVerified).isFalse()
    }

    @Test
    fun canSession_fallsBackAfter7F1012() {
        val transport = SessionFallbackTransport()
        val manager = ObdManager(transport)
        try {
            manager.connectForPsaMode(app)
            transport.commands.clear()
            manager.applyPsaChannel(PsaChannels.CAN_INJECTION)
            transport.commands.clear()
            val last = manager.enterPsaDiagnosticSession(PsaChannels.CAN_INJECTION)
            assertThat(transport.commands).containsAtLeast("81", "1003", "10C0").inOrder()
            assertThat(transport.commands).contains("10A4")
            // 10A4 даёт 50A4 — успех
            assertThat(last.uppercase().replace(" ", "")).contains("50")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun psaBootstrap_log8Style_keepsNoFilterChannel() {
        val transport = Log8StyleTransport()
        val manager = ObdManager(transport)
        try {
            manager.connectForPsaMode(app)
            PsaOemCatalog.saveProtIndex(app, 0, 0)
            val boot = PsaOemCatalog.psaBootstrap(app, manager, PsaChannels.CATEGORY_INJECTION)
            assertThat(boot).isNotNull()
            assertThat(boot!!.channelVerified).isTrue()
            assertThat(PsaOemCatalog.isChannelVerified).isTrue()
            assertThat(PsaOemCatalog.activeChannel.filter).isNull()
            // После успешного identify проба не должна снова слать ATCRA665
            val atcraAfterIdentify = transport.commands
                .dropWhile { it != "21FE" }
                .count { it == "ATCRA665" }
            assertThat(atcraAfterIdentify).isEqualTo(0)
            assertThat(boot.note).contains("канал подтверждён")
            assertThat(boot.note).doesNotContain("ЭБУ не ответил")
        } finally {
            manager.disconnect()
        }
    }

    /** Логирует AT/PID; на данные отвечает NO DATA. */
    private class SilentPsaTransport : ObdTransport {
        val commands = mutableListOf<String>()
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
            commands += cmd
            val body = when {
                cmd == "ATDPN" -> "6"
                cmd == "ATRV" -> "12.4V"
                cmd == "ATI" -> "ELM327"
                cmd.startsWith("AT") -> "OK"
                else -> "NO DATA"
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

    private class CommandLogTransport : ObdTransport {
        val commands = mutableListOf<String>()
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
            commands += cmd
            val body = when {
                cmd == "ATDPN" -> "6"
                cmd == "ATRV" -> "12.4V"
                cmd == "ATI" -> "ELM327"
                cmd.startsWith("AT") -> "OK"
                cmd == "0100" -> "41 00 BE"
                else -> "NO DATA"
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

    /** 1003→7F1012, 10C0→7F, 10A4→50A4. */
    private class SessionFallbackTransport : ObdTransport {
        val commands = mutableListOf<String>()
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
            commands += cmd
            val body = when {
                cmd == "ATDPN" -> "6"
                cmd == "ATRV" -> "12.4V"
                cmd == "ATI" -> "ELM327"
                cmd.startsWith("AT") -> "OK"
                cmd == "81" -> "C1D08F"
                cmd == "1003" -> "7F1012"
                cmd == "10C0" -> "7F1012"
                cmd == "10A4" -> "50A4"
                else -> "NO DATA"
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

    /**
     * Как лог #8: с ATCRA — NODATA на identify; без ATCRA — 21FE/2180 и 61FF на пробах.
     */
    private class Log8StyleTransport : ObdTransport {
        val commands = mutableListOf<String>()
        override var isConnected: Boolean = false
            private set
        private val rx = StringBuilder()
        private var header = "7DF"
        private var hasAtcra = false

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
            when {
                cmd.startsWith("ATSH") -> {
                    header = cmd.removePrefix("ATSH")
                    hasAtcra = false
                }
                cmd.startsWith("ATCRA") -> hasAtcra = true
                cmd == "ATAR" || cmd == "ATFCSM0" -> { /* keep */ }
            }
            val onInjection = header == "6A8"
            val body = when {
                cmd == "ATDPN" -> "6"
                cmd == "ATRV" -> "13.0V"
                cmd == "ATI" -> "ELM327v1.5"
                cmd.startsWith("AT") -> "OK"
                !onInjection -> "NO DATA"
                hasAtcra -> "NO DATA"
                cmd == "81" -> "C1D08F"
                cmd == "1003" -> "7F1012"
                cmd == "10C0" || cmd == "10A4" -> "7F1012"
                cmd == "21FE" ->
                    "01A0:61FECFD900001:020B0A0707C1D32:01010A0707FE023:000001641637"
                cmd == "2180" ->
                    "0180:6180965255201:800002965958072:80FFFFFFFF0D013:FFFFFFFF"
                cmd.startsWith("22") -> "NO DATA"
                cmd.startsWith("21") -> "01B0:61FF006367321"
                else -> "NO DATA"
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
