package com.example.obdaiscanner.transport

import com.example.obdaiscanner.DebugLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Демо-ELM327: без железа отвечает на AT/OBD команды.
 * Симулирует MIL, DTC P0171/P0300/P0420 и живые PID.
 */
class DemoTransport : ObdTransport {

    private val connected = AtomicBoolean(false)
    private val rx = LinkedBlockingQueue<Byte>()
    private var headersOn = true
    private var echoOn = false
    private var currentHeader = "7E0"
    private var tick = 0
    private var milOn = true
    private var dtcCleared = false

    override val isConnected: Boolean get() = connected.get()

    override fun connect() {
        connected.set(true)
        rx.clear()
        tick = 0
        milOn = true
        dtcCleared = false
        headersOn = true
        echoOn = false
        currentHeader = "7E0"
        DebugLog.i("DEMO: виртуальный ELM327 подключён")
    }

    override fun disconnect() {
        connected.set(false)
        rx.clear()
        DebugLog.i("DEMO: отключён")
    }

    override fun write(data: ByteArray) {
        if (!connected.get()) return
        val raw = String(data, Charsets.US_ASCII).trim().trimEnd('\r', '\n')
        if (raw.isEmpty()) return
        DebugLog.d("DEMO parse: $raw")
        val reply = handle(raw)
        enqueue(reply)
    }

    override fun read(buffer: ByteArray, timeoutMs: Long): Int {
        if (!connected.get()) return -1
        val deadline = System.currentTimeMillis() + timeoutMs
        var n = 0
        while (n < buffer.size && System.currentTimeMillis() < deadline) {
            val wait = (deadline - System.currentTimeMillis()).coerceAtLeast(1)
            val b = rx.poll(wait, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
            buffer[n++] = b
            // забрать накопившееся
            while (n < buffer.size) {
                val more = rx.poll() ?: break
                buffer[n++] = more
            }
        }
        return n
    }

    private fun enqueue(text: String) {
        text.toByteArray(Charsets.US_ASCII).forEach { rx.offer(it) }
    }

    private fun handle(cmd: String): String {
        val c = cmd.uppercase().replace(" ", "")
        val body = when {
            c == "ATZ" || c == "ATD" || c == "ATWS" -> {
                headersOn = true
                echoOn = true
                "ELM327 v1.5 DEMO"
            }
            c == "ATE0" -> { echoOn = false; "OK" }
            c == "ATE1" -> { echoOn = true; "OK" }
            c == "ATL0" || c == "ATL1" || c == "ATS0" || c == "ATS1" || c == "ATAL" -> "OK"
            c.startsWith("ATST") -> "OK"
            c == "ATH0" -> { headersOn = false; "OK" }
            c == "ATH1" -> { headersOn = true; "OK" }
            c == "ATSP0" || c.startsWith("ATSP") -> "OK"
            c == "ATAR" -> "OK"
            c.startsWith("ATSH") -> {
                currentHeader = c.removePrefix("ATSH")
                "OK"
            }
            c.startsWith("ATCRA") || c.startsWith("ATCF") || c.startsWith("ATCM") -> "OK"
            c == "ATI" -> "ELM327 v1.5 DEMO"
            c == "0100" -> frame("4100BE3EB813")
            c == "0120" -> frame("4120A01B0000")
            c == "0140" -> frame("4140FED00000")
            c == "0101" -> {
                val a = if (milOn && !dtcCleared) 0x83 else 0x00 // MIL + 3 DTC
                frame("4101" + "%02X".format(a) + "000000")
            }
            c == "03" -> {
                if (dtcCleared) frame("430000")
                else frame("43017103000420") // P0171, P0300, P0420
            }
            c == "07" -> {
                if (dtcCleared) frame("470000")
                else frame("470171") // pending P0171
            }
            c == "04" -> {
                dtcCleared = true
                milOn = false
                frame("44")
            }
            c == "0902" -> vinFrame()
            c == "22F187" -> frame("62F1874544433137") // "EDC17" ascii-ish demo
            c == "22F190" -> frame("62F190564633") // start of VIN VF3…
            c == "22F191" -> frame("62F19144454D4F") // "DEMO"
            c == "22F19E" -> frame("62F19E43414C31")
            c.startsWith("01") && c.length == 4 -> pidMode01(c)
            c.startsWith("22") -> "NO DATA"
            else -> {
                if (c.startsWith("AT")) "OK" else "NO DATA"
            }
        }
        tick++
        val echo = if (echoOn) "$cmd\r" else ""
        return echo + body + "\r>"
    }

    private fun frame(payloadNoSpaces: String): String {
        val payload = payloadNoSpaces.replace(" ", "")
        return if (headersOn) {
            val resp = responseId(currentHeader)
            // ISO-TP single frame: PCI length = число байт payload
            val pci = "%02X".format((payload.length / 2).coerceAtMost(7))
            "$resp $pci ${payload.chunked(2).joinToString(" ")}"
        } else {
            // ATH0: без заголовка CAN — так парсер Mode 01 стабильнее
            payload.chunked(2).joinToString(" ")
        }
    }

    private fun responseId(req: String): String = when (req.uppercase()) {
        "7E0" -> "7E8"
        "7E1" -> "7E9"
        "7E2" -> "7EA"
        "7DF" -> "7E8"
        "760" -> "768"
        "7B0" -> "7B8"
        "780" -> "788"
        "726" -> "72E"
        "720" -> "728"
        else -> "7E8"
    }

    private fun vinFrame(): String {
        // упрощённый 0902: 49 02 + ASCII VIN
        val vin = "VF3DEMO0AI0SCAN01" // 17 chars, WMI VF3 → PSA diesel profile
        val hex = vin.map { "%02X".format(it.code) }.joinToString("")
        return frame("4902" + hex)
    }

    private fun pidMode01(cmd: String): String {
        val noise = Random.nextDouble(-1.0, 1.0)
        val rpm = (780 + tick % 40 + noise * 5).roundToInt().coerceIn(600, 1200)
        val speed = (tick / 5) % 60
        val coolant = (88 + (tick % 7) + noise).roundToInt()
        val stft = (3.0 + noise).coerceIn(-15.0, 15.0)
        val ltft = (8.0 + noise * 0.5).coerceIn(-20.0, 20.0)
        val map = 35 + tick % 5
        val maf = 3.2 + noise * 0.2
        val thr = 8.0 + kotlin.math.abs(noise)
        val volt = 14.1 + noise * 0.05
        val iat = 32 + tick % 3
        val load = 18 + tick % 4
        val fuel = 55
        val oil = 95

        fun u8(v: Int) = "%02X".format(v and 0xFF)
        fun trim(v: Double) = u8(((v + 100) * 128 / 100).roundToInt().coerceIn(0, 255))
        fun rpmBytes(r: Int): String {
            val raw = r * 4
            return u8(raw shr 8) + u8(raw and 0xFF)
        }
        fun mafBytes(g: Double): String {
            val raw = (g * 100).roundToInt()
            return u8(raw shr 8) + u8(raw and 0xFF)
        }
        fun voltBytes(v: Double): String {
            val raw = (v * 1000).roundToInt()
            return u8(raw shr 8) + u8(raw and 0xFF)
        }
        fun pct(v: Double) = u8((v * 255 / 100).roundToInt().coerceIn(0, 255))
        fun temp(v: Int) = u8(v + 40)

        val data = when (cmd) {
            "0104" -> u8(load)
            "0105" -> temp(coolant)
            "0106" -> trim(stft)
            "0107" -> trim(ltft)
            "0108" -> trim(stft * 0.8)
            "0109" -> trim(ltft * 0.9)
            "010A" -> u8(100)
            "010B" -> u8(map)
            "010C" -> rpmBytes(rpm)
            "010D" -> u8(speed)
            "010E" -> u8(((12.0 + 64) * 2).roundToInt())
            "010F" -> temp(iat)
            "0110" -> mafBytes(maf)
            "0111" -> pct(thr)
            "0114", "0115" -> u8(90) + u8(128) // ~0.45V
            "011C" -> u8(6)
            "011F" -> u8(0) + u8((tick * 2) and 0xFF)
            "0121" -> u8(0) + u8(12)
            "012F" -> pct(fuel.toDouble())
            "0130" -> u8(40)
            "0131" -> u8(0) + u8(200)
            "0133" -> u8(100)
            "013C" -> {
                val t = ((450.0 + 40) * 10).roundToInt()
                u8(t shr 8) + u8(t and 0xFF)
            }
            "0142" -> voltBytes(volt)
            "0143" -> {
                val a = (load * 255 / 100)
                u8(0) + u8(a)
            }
            "0144" -> u8(0x80) + u8(0x00) // ~1.0 eq
            "0145", "0147", "0149", "014A", "014C" -> pct(thr)
            "0146" -> temp(22)
            "0151" -> u8(1)
            "015B" -> pct(62.0)
            "015C" -> temp(oil)
            "015E" -> {
                val r = (1.8 * 20).roundToInt()
                u8(r shr 8) + u8(r and 0xFF)
            }
            else -> return "NO DATA"
        }
        return frame("41" + cmd.substring(2) + data)
    }
}
