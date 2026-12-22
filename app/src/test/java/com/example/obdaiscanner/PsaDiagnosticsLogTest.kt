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
 * Подробная диагностика PSA: по логу должно быть видно каждый шаг настройки канала,
 * отказ адаптера на flow control и состояние «железа», когда ЭБУ молчит.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PsaDiagnosticsLogTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PsaOemCatalog.ensureLoaded(app)
        PsaOemCatalog.resetSession()
        DebugLog.enabled = true
        DebugLog.clear()
    }

    @After
    fun tearDown() {
        DebugLog.enabled = false
        PsaOemCatalog.resetSession()
    }

    @Test
    fun applyChannel_logsEveryStepAndFlowControl() {
        val manager = ObdManager(ScriptedTransport())
        try {
            manager.connect()
            DebugLog.clear()
            manager.applyPsaChannel(PsaChannels.CAN_INJECTION)
            val log = DebugLog.snapshot()

            assertThat(log).contains("PSA канал настроен (AT OK): CAN 6A8/665 INJECTION")
            assertThat(log).contains("ATSH6A8=OK")
            assertThat(log).contains("ATCRA665=OK")
            assertThat(log).contains("ATFCSH6A8=OK")
            assertThat(log).contains("ATFCSD300000=OK")
            assertThat(log).contains("ATFCSM1=OK")
            assertThat(log).contains("протокол адаптера: ATDPN=")
            // Всё подтвердилось — предупреждения о клоне быть не должно
            assertThat(log).doesNotContain("не подтверждены")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun applyChannel_warnsWhenAdapterRejectsFlowControl() {
        // Клон ELM327 без поддержки ATFCSM/ATCRA: команды «приняты», но эффекта нет.
        val manager = ObdManager(ScriptedTransport(rejected = setOf("ATFCSM1", "ATCRA665")))
        try {
            manager.connect()
            DebugLog.clear()
            manager.applyPsaChannel(PsaChannels.CAN_INJECTION)
            val log = DebugLog.snapshot()

            assertThat(log).contains("ATFCSM1=?")
            assertThat(log).contains("не подтверждены ATCRA665,ATFCSM1")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun silentEcu_logsPerChannelAttemptsAndAdapterState() {
        // Ни один канал не ответил: в логе должны остаться попытки по каналам и снимок адаптера.
        val manager = ObdManager(ScriptedTransport())
        try {
            manager.connect()
            DebugLog.clear()
            val identity = PsaOemCatalog.identifyEcu(manager, reuseRecent = false)
            val log = DebugLog.snapshot()

            assertThat(identity.isKnown).isFalse()
            assertThat(log).contains("PSA identify: ЭБУ=")
            assertThat(log).contains("порядок [CAN 6A8/665 INJECTION")
            assertThat(log).contains("PSA identify [CAN 6A8/665 INJECTION]")
            assertThat(log).contains("21FE=")
            assertThat(log).contains("ни один канал не ответил")
            // Снимок «железа»: версия, фактический протокол, питание
            assertThat(log).contains("адаптер:")
            assertThat(log).contains("ATDPN=")
            assertThat(log).contains("питание=")
        } finally {
            manager.disconnect()
        }
    }

    @Test
    fun negativeResponse_isReportedAsRefusalNotSilence() {
        // 7F 21 12 — ЭБУ услышал, но отказал: это другой диагноз, чем NODATA.
        val manager = ObdManager(ScriptedTransport(answers = mapOf("6A8|21FE" to "7F2112")))
        try {
            manager.connect()
            DebugLog.clear()
            PsaOemCatalog.identifyEcu(manager, reuseRecent = false)
            val log = DebugLog.snapshot()
            assertThat(log).contains("ответил отказом")
            assertThat(log).contains("нужен вход в сессию")
        } finally {
            manager.disconnect()
        }
    }

    /**
     * Адаптер-скрипт: AT-команды → OK (кроме [rejected] → «?»),
     * остальное — из [answers] по ключу «заголовок|команда», иначе NO DATA.
     */
    private class ScriptedTransport(
        private val answers: Map<String, String> = emptyMap(),
        private val rejected: Set<String> = emptySet()
    ) : ObdTransport {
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
                cmd in rejected -> "?"
                cmd.startsWith("ATSH") -> {
                    header = cmd.removePrefix("ATSH")
                    "OK"
                }
                cmd == "ATDPN" -> "6"
                cmd == "ATDP" -> "ISO 15765-4 (CAN 11/500)"
                cmd == "ATRV" -> "12.4V"
                cmd == "ATI" -> "ELM327 v1.5"
                cmd.startsWith("AT") -> "OK"
                else -> answers["$header|$cmd"] ?: "NO DATA"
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
