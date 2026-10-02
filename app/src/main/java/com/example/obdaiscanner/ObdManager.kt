package com.example.obdaiscanner

import android.content.Context
import com.example.obdaiscanner.transport.DemoTransport
import com.example.obdaiscanner.transport.ObdTransport

/**
 * Работа с ELM327 через произвольный транспорт (BT Classic / BLE / Wi-Fi).
 */
class ObdManager(var transport: ObdTransport) {

    val isConnected: Boolean get() = transport.isConnected

    @Volatile
    var currentModule: EcuModule = VehicleCatalog.MODULES.first()
        private set

    /** PID из JSON-профиля ЭБУ (Mode 22 OEM и т.п.). */
    @Volatile
    var profilePids: List<PidDef> = emptyList()
        private set

    @Volatile
    var activeProfile: EcuProfile? = null
        private set

    /** Зафиксированный протокол после ATSP0 (ATDPN), для soft-reconnect. */
    @Volatile
    var lockedProtocol: String? = null
        private set

    /** Объединённый список PID текущего блока + профиля. */
    fun effectivePids(): List<PidDef> {
        val byCmd = linkedMapOf<String, PidDef>()
        currentModule.pids.forEach { byCmd[it.command.uppercase()] = it }
        profilePids.forEach { byCmd.putIfAbsent(it.command.uppercase(), it) }
        return byCmd.values.toList()
    }

    /** Подключение + инициализация адаптера. Блокирующий вызов — в фоновом потоке. */
    fun connect() {
        DebugLog.i("OBD connect via ${transport.javaClass.simpleName}")
        transport.connect()
        val demo = transport is DemoTransport
        sendCommand("ATZ", timeoutMs = if (demo) 800 else 3000)
        Thread.sleep(if (demo) 200 else 1500)
        sendCommand("ATWS", timeoutMs = if (demo) 400 else 2000)
        sendCommand("ATD")
        sendCommand("ATE0")
        sendCommand("ATL0")
        sendCommand("ATS0")
        sendCommand("ATH0")
        sendCommand("ATAL")
        sendCommand("ATSP0")
        lockProtocolFromAdapter()
        sendCommand("ATST32")
        selectModule(currentModule)
        activeProfile?.let { applyProfileHeaders(it) }
        DebugLog.i("OBD init done, module=${currentModule.id} proto=${lockedProtocol ?: "?"}")
    }

    private fun lockProtocolFromAdapter() {
        val raw = sendCommand("ATDPN", timeoutMs = 800)
        lockedProtocol = ObdParsers.parseProtocolNumber(raw)
        if (lockedProtocol != null) {
            DebugLog.i("Protocol locked: ATSP${lockedProtocol}")
        } else {
            DebugLog.d("ATDPN: $raw (не зафиксирован)")
        }
    }

    fun clearProfile() {
        activeProfile = null
        profilePids = emptyList()
    }

    fun applyProfile(profile: EcuProfile?) {
        activeProfile = profile
        profilePids = profile?.pids.orEmpty()
        DebugLog.i("ECU profile=${profile?.id ?: "none"} pids=${profilePids.size}")
        if (profile != null && transport.isConnected) {
            applyProfileHeaders(profile)
        }
    }

    /** ATSH/ATCRA из JSON-профиля (OEM Mode 22), если заданы. */
    fun applyProfileHeaders(profile: EcuProfile) {
        if (!transport.isConnected) return
        if (profile.requestHeader.isBlank()) return
        sendCommand("ATAR")
        sendCommand("ATSH${profile.requestHeader}")
        if (!profile.responseFilter.isNullOrBlank()) {
            sendCommand("ATCRA${profile.responseFilter}")
        }
        DebugLog.i("Profile headers ATSH=${profile.requestHeader} CRA=${profile.responseFilter}")
    }

    data class EcuDetectResult(
        val vin: String?,
        val profile: EcuProfile?,
        val udsOk: Boolean,
        val notes: List<String>
    )

    /**
     * Автоопределение: VIN (0902) → WMI-профиль; плюс проба UDS 22F187/22F190.
     * @param preferHeader временно ATSH для детекта (обычно 7E0)
     */
    fun detectEcu(context: Context, preferHeader: String = "7E0"): EcuDetectResult {
        val notes = mutableListOf<String>()
        val prev = currentModule
        try {
            if (preferHeader.isNotBlank()) {
                sendCommand("ATAR")
                sendCommand("ATSH$preferHeader")
            }
            val vin = try {
                readVin()
            } catch (_: Exception) {
                null
            }
            if (vin != null) notes += "VIN: $vin" else notes += "VIN: нет ответа 0902"

            var udsOk = false
            for (cmd in listOf("22F187", "22F190", "22F191")) {
                val hex = sendCommand(cmd, timeoutMs = 1500).replace(" ", "").uppercase()
                val expect = "62" + cmd.substring(2)
                if (hex.contains(expect) && !hex.contains("NODATA") && !hex.contains("ERROR")) {
                    udsOk = true
                    notes += "UDS OK: $cmd"
                    break
                }
            }
            if (!udsOk) notes += "UDS Mode 22 identity: нет ответа (клон/протокол)"

            var profile = EcuProfiles.matchByVin(context, vin)
            if (profile == null && udsOk) {
                profile = EcuProfiles.byId(context, "generic_uds")
                notes += "Профиль: generic_uds (по Mode 22)"
            } else if (profile != null) {
                notes += "Профиль по VIN: ${profile.title}"
            } else {
                notes += "Профиль: не выбран"
            }

            if (profile != null && profile.detectCommands.isNotEmpty()) {
                val any = profile.detectCommands.any { cmd ->
                    val hex = sendCommand(cmd, timeoutMs = 1200).replace(" ", "").uppercase()
                    val expect = if (cmd.startsWith("22")) "62" + cmd.substring(2).uppercase() else ""
                    expect.isNotEmpty() && hex.contains(expect) && !hex.contains("NODATA")
                }
                if (any) notes += "detectCommands: OK"
                else notes += "detectCommands: слабо (PID профиля всё равно доступны для пробы)"
            }

            applyProfile(profile)
            return EcuDetectResult(vin, profile, udsOk, notes)
        } finally {
            selectModule(prev)
            // после restore модуля снова выставить headers профиля (OEM Mode 22)
            activeProfile?.let { applyProfileHeaders(it) }
        }
    }

    fun disconnect() = transport.disconnect()

    /**
     * Одна попытка soft-reconnect (не для Demo).
     * @return true если транспорт снова жив и init прошёл.
     */
    @Synchronized
    fun trySoftReconnect(): Boolean {
        if (transport is DemoTransport) return false
        DebugLog.w("OBD soft-reconnect…")
        return try {
            try {
                transport.disconnect()
            } catch (_: Exception) {
            }
            transport.connect()
            sendCommand("ATE0", timeoutMs = 1500)
            sendCommand("ATL0")
            sendCommand("ATS0")
            sendCommand("ATH0")
            sendCommand("ATAL")
            val proto = lockedProtocol
            if (!proto.isNullOrBlank()) {
                sendCommand("ATSP$proto")
            } else {
                sendCommand("ATSP0")
                lockProtocolFromAdapter()
            }
            sendCommand("ATST32")
            selectModule(currentModule)
            activeProfile?.let { applyProfileHeaders(it) }
            val ok = transport.isConnected
            DebugLog.i("OBD soft-reconnect ${if (ok) "OK" else "FAIL"}")
            ok
        } catch (e: Exception) {
            DebugLog.e("softReconnect", e)
            false
        }
    }

    @JvmName("setTransportCustom")
    fun setTransport(t: ObdTransport) {
        if (transport.isConnected) transport.disconnect()
        transport = t
        lockedProtocol = null
    }

    /**
     * Переключение блока ЭБУ: ATSH + опционально ATCRA.
     * Вызывать в фоне после connect.
     */
    fun selectModule(module: EcuModule): String {
        currentModule = module
        if (!transport.isConnected) return "not connected"
        val log = StringBuilder()
        sendCommand("ATAR").also { log.append("ATAR: $it; ") }
        if (module.requestHeader.isNotBlank()) {
            sendCommand("ATSH${module.requestHeader}").also { log.append("ATSH: $it; ") }
        }
        if (!module.responseFilter.isNullOrBlank()) {
            sendCommand("ATCRA${module.responseFilter}").also { log.append("ATCRA: $it") }
        }
        return log.toString().trim()
    }

    /** Сброс хвоста предыдущего ответа перед новой командой. */
    private fun drainRx(maxMs: Long = 80) {
        if (!transport.isConnected) return
        val buf = ByteArray(256)
        val deadline = System.currentTimeMillis() + maxMs
        var total = 0
        while (System.currentTimeMillis() < deadline) {
            val n = transport.read(buf, 25)
            if (n < 0) break
            if (n == 0) break
            total += n
        }
        if (total > 0) DebugLog.d("drainRx: discarded $total bytes")
    }

    /** Отправка команды, возврат очищенного ответа. ELM327 требует \\r в конце. */
    @Synchronized
    fun sendCommand(cmd: String, timeoutMs: Long = 2500): String {
        if (!transport.isConnected) {
            DebugLog.w("sendCommand($cmd): not connected")
            return "ERROR"
        }
        val trimmed = cmd.trim()
        DebugLog.tx(trimmed)
        val t0 = System.currentTimeMillis()
        drainRx()
        try {
            transport.write((trimmed + "\r").toByteArray(Charsets.US_ASCII))
        } catch (e: Exception) {
            DebugLog.e("sendCommand write", e)
            return "ERROR"
        }
        val sb = StringBuilder()
        val buf = ByteArray(256)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val slice = (deadline - System.currentTimeMillis()).coerceIn(50, 400)
            val n = try {
                transport.read(buf, slice)
            } catch (e: Exception) {
                DebugLog.e("sendCommand read", e)
                -1
            }
            if (n > 0) {
                sb.append(String(buf, 0, n, Charsets.US_ASCII))
                if (sb.contains(">")) break
                val up = sb.toString().uppercase()
                if (up.contains("NO DATA") || up.contains("UNABLETOCONNECT") ||
                    up.contains("STOPPED") || up.contains("CAN ERROR") ||
                    up.contains("BUS INIT") && up.contains("ERROR")
                ) {
                    if (up.contains(">") || System.currentTimeMillis() + 120 >= deadline) break
                }
            } else if (n < 0) break
        }
        val raw = sb.toString()
        if (raw.isBlank() && !transport.isConnected) {
            DebugLog.w("sendCommand($trimmed): empty + link down")
            return "ERROR"
        }
        val cleaned = sanitizeResponse(raw, trimmed)
        DebugLog.rx(cleaned.ifBlank { "(empty raw=${raw.take(80)})" })
        DebugLog.d("cmd ${trimmed}: ${System.currentTimeMillis() - t0} ms")
        return cleaned
    }

    private fun sanitizeResponse(raw: String, cmd: String): String {
        var s = raw
            .replace(">", "")
            .replace("SEARCHING...", "", ignoreCase = true)
            .replace("BUS INIT: OK", "", ignoreCase = true)
            .replace("BUS INIT:ERROR", "", ignoreCase = true)
            .replace("\r", "")
            .replace("\n", "")
            .replace("\t", "")
            .replace(" ", "")
        if (s.startsWith(cmd, ignoreCase = true)) {
            s = s.substring(cmd.length)
        } else {
            s = s.replace(cmd, "", ignoreCase = true)
        }
        return s.trim()
    }

    fun decodeDtc(twoBytes: Int): String = ObdParsers.decodeDtc(twoBytes)

    private fun isBroadcastModule(): Boolean =
        currentModule.requestHeader.equals("7DF", ignoreCase = true) ||
            currentModule.id.equals("broadcast", ignoreCase = true)

    fun readDtcs(): List<String> {
        if (isBroadcastModule()) {
            DebugLog.w("readDtcs: skip on broadcast 7DF — временно ATSH7E0")
            val prev = currentModule
            return try {
                sendCommand("ATAR")
                sendCommand("ATSH7E0")
                ObdParsers.parseDtcPayload(sendCommand("03"), "43")
            } finally {
                selectModule(prev)
                activeProfile?.let { applyProfileHeaders(it) }
            }
        }
        return ObdParsers.parseDtcPayload(sendCommand("03"), "43")
    }

    fun readPendingDtcs(): List<String> {
        if (isBroadcastModule()) {
            val prev = currentModule
            return try {
                sendCommand("ATAR")
                sendCommand("ATSH7E0")
                ObdParsers.parseDtcPayload(sendCommand("07"), "47")
            } finally {
                selectModule(prev)
                activeProfile?.let { applyProfileHeaders(it) }
            }
        }
        return ObdParsers.parseDtcPayload(sendCommand("07"), "47")
    }

    /** Permanent DTC (Mode 0A), если ЭБУ отвечает. */
    fun readPermanentDtcs(): List<String> {
        if (isBroadcastModule()) {
            val prev = currentModule
            return try {
                sendCommand("ATAR")
                sendCommand("ATSH7E0")
                ObdParsers.parseDtcPayload(sendCommand("0A"), "4A")
            } finally {
                selectModule(prev)
                activeProfile?.let { applyProfileHeaders(it) }
            }
        }
        return ObdParsers.parseDtcPayload(sendCommand("0A"), "4A")
    }

    fun clearDtcs(): String = sendCommand("04")

    fun readMilStatus(): Pair<Boolean, Int> {
        val hex = sendCommand("0101").replace(" ", "")
        val idx = hex.indexOf("4101")
        if (idx < 0) return false to 0
        val a = hex.substring(idx + 4, idx + 6).toIntOrNull(16) ?: return false to 0
        return ((a and 0x80) != 0) to (a and 0x7F)
    }

    /** VIN (Mode 09 PID 02), если ЭБУ отвечает. */
    fun readVin(): String? {
        val raw = sendCommand("0902", timeoutMs = 3000)
        return ObdParsers.parseVinPayload(raw)
    }

    companion object {
        val PIDS: LinkedHashMap<String, Triple<String, String, (Int, Int) -> Double>> =
            LinkedHashMap<String, Triple<String, String, (Int, Int) -> Double>>().apply {
                VehicleCatalog.ENGINE_PIDS.forEach { pid ->
                    put(pid.command, Triple(pid.name, pid.unit) { a, b ->
                        pid.formula(listOf(a, b)) ?: 0.0
                    })
                }
            }
    }

    /** Чтение PID по определению (Mode 01 / Mode 22). */
    fun readPid(def: PidDef, timeoutMs: Long = 1200): Double? {
        val hex = sendCommand(def.command, timeoutMs = timeoutMs).replace(" ", "").uppercase()
        if (hex.contains("NODATA") || hex.contains("UNABLETOCONNECT") ||
            hex.contains("STOPPED") || hex.contains("ERROR") || hex.contains("?")
        ) return null

        val expect = when (def.decode) {
            PidDef.Decode.MODE01 -> {
                if (def.command.length < 4) return null
                "41" + def.command.substring(2).uppercase()
            }
            PidDef.Decode.MODE22 -> {
                if (!def.command.startsWith("22")) return null
                "62" + def.command.substring(2).uppercase()
            }
            PidDef.Decode.RAW -> ""
        }

        val idx = if (expect.isEmpty()) 0 else hex.indexOf(expect)
        if (idx < 0) return null
        val start = idx + expect.length
        val need = def.bytes.coerceAtLeast(1)
        if (start + need * 2 > hex.length) return null
        val bytes = mutableListOf<Int>()
        var i = start
        while (i + 2 <= hex.length && bytes.size < need) {
            val pair = hex.substring(i, i + 2)
            val v = pair.toIntOrNull(16) ?: break
            bytes.add(v)
            i += 2
        }
        if (bytes.size < need) return null
        return def.formula(bytes)
    }

    /** Старый API: по строке команды Mode 01. */
    fun readPid(pid: String): Double? {
        val def = effectivePids().firstOrNull { it.command.equals(pid, true) }
            ?: VehicleCatalog.findPid(pid)
            ?: return null
        return readPid(def)
    }

    data class SensorReading(
        val def: PidDef,
        val value: Double
    )

    /**
     * Однократный скан: по битовой маске 01xx (если доступна) + опрос PID блока.
     * Возвращает только датчики, которые реально ответили.
     */
    fun scanFoundSensors(): List<SensorReading> {
        DebugLog.i("scanFoundSensors module=${currentModule.id}")
        val candidates = linkedSetOf<PidDef>()

        val supportedIds = mutableSetOf<Int>()
        var base = 0x00
        while (base <= 0x80) {
            val cmd = "01%02X".format(base)
            val hex = sendCommand(cmd).replace(" ", "").uppercase()
            val expect = "41%02X".format(base)
            val idx = hex.indexOf(expect)
            if (idx < 0 || hex.contains("NODATA")) break
            val start = idx + expect.length
            if (start + 8 > hex.length) break
            val b0 = hex.substring(start, start + 2).toIntOrNull(16) ?: break
            val b1 = hex.substring(start + 2, start + 4).toIntOrNull(16) ?: break
            val b2 = hex.substring(start + 4, start + 6).toIntOrNull(16) ?: break
            val b3 = hex.substring(start + 6, start + 8).toIntOrNull(16) ?: break
            val bits = listOf(b0, b1, b2, b3)
            for (byteIdx in 0..3) {
                for (bit in 0..7) {
                    if ((bits[byteIdx] and (0x80 shr bit)) != 0) {
                        val pidNum = base + byteIdx * 8 + bit + 1
                        if (pidNum <= 0xFF) supportedIds.add(pidNum)
                    }
                }
            }
            val contBit = when (base) {
                0x00 -> (b3 and 0x01) != 0
                0x20 -> (b3 and 0x01) != 0
                0x40 -> (b3 and 0x01) != 0
                0x60 -> (b3 and 0x01) != 0
                else -> false
            }
            if (!contBit) break
            base += 0x20
        }

        if (supportedIds.isNotEmpty()) {
            DebugLog.i("Support bitmask PIDs: ${supportedIds.size} шт.")
            VehicleCatalog.ENGINE_PIDS.forEach { def ->
                if (!def.command.startsWith("01") || def.command.length != 4) return@forEach
                val id = def.command.substring(2).toIntOrNull(16) ?: return@forEach
                if (id in supportedIds) candidates.add(def)
            }
            currentModule.pids.forEach { def ->
                if (!def.command.startsWith("01") || def.command.length != 4) return@forEach
                val id = def.command.substring(2).toIntOrNull(16) ?: return@forEach
                if (id in supportedIds) candidates.add(def)
            }
        }

        effectivePids().forEach { candidates.add(it) }

        val found = mutableListOf<SensorReading>()
        candidates.forEach { def ->
            val v = readPid(def)
            if (v != null) {
                found += SensorReading(def, v)
                DebugLog.d("FOUND ${def.command} ${def.name}=$v ${def.unit}")
            } else {
                DebugLog.d("SKIP ${def.command} ${def.name}")
            }
        }
        DebugLog.i("scanFoundSensors: ${found.size} из ${candidates.size}")
        return found
    }
}
