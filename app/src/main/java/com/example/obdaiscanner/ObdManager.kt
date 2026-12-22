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

    /**
     * ATCRA из профиля разрешён только после подтверждённого UDS.
     * На клонах ELM327 v1.5 слепой ATCRA7E8 даёт NODATA и зависания (см. Mode 0A в логе).
     */
    @Volatile
    var profileCanFilter: Boolean = false
        private set

    /** PID выбранного набора расширенных PID (CSV): своя формула и свой ATSH у каждой строки. */
    @Volatile
    var extPids: List<PidDef> = emptyList()
        private set

    @Volatile
    var activePidSet: PidSet? = null
        private set

    /** ATSH, выставленный под конкретный PID набора (null — штатный заголовок блока). */
    @Volatile
    private var pidHeaderOverride: String? = null

    /** Последовательность инициализации, применённая при последнем connect. */
    @Volatile
    private var initCommands: List<String> = emptyList()

    /** Активный канал OEM-диагностики PSA (null — штатная OBD-адресация). */
    @Volatile
    var psaChannel: PsaChannel? = null
        private set

    @Volatile
    private var psaKeepAliveAt = 0L

    /** Сколько раз tester present не подтвердился подряд — для лога. */
    @Volatile
    private var keepAliveMisses = 0

    /** Сколько раз подряд не помог hardRecover — чтобы не крутить его бесконечно. */
    @Volatile
    private var hardRecoverStreak = 0
    @Volatile
    private var hardRecoverAt = 0L

    /** Анти-спам для сообщений о сбое шины (BUSINIT/STOPPED идут пачками). */
    @Volatile
    private var lastWedgedToken: String? = null
    @Volatile
    private var lastWedgedAt = 0L

    /** Объединённый список PID текущего блока + профиля + набора расширенных PID. */
    fun effectivePids(): List<PidDef> {
        // Ключ — команда + имя: один ответ может давать несколько датчиков
        // (MIL и число ошибок из PID 0101, несколько полей кадра 21CB…).
        val seen = HashSet<String>()
        val out = mutableListOf<PidDef>()
        currentModule.pids.forEach { if (seen.add(it.key())) out += it }
        val moduleCommands = currentModule.pids.mapTo(HashSet()) { it.command.uppercase() }
        profilePids.forEach {
            // Mode 01 профиля повторяет каталог блока другими словами — не дублируем ряд
            if (it.decode == PidDef.Decode.MODE01 && it.command.uppercase() in moduleCommands) {
                return@forEach
            }
            if (seen.add(it.key())) out += it
        }
        extPids.forEach { if (seen.add(it.key())) out += it }
        return out
    }

    /** Подключить набор расширенных PID; null — выключить. */
    fun applyPidSet(set: PidSet?) {
        activePidSet = set
        extPids = set?.pids.orEmpty()
        DebugLog.i("PID set=${set?.id ?: "none"} pids=${extPids.size}")
    }

    /**
     * Подключение + инициализация адаптера. Блокирующий вызов — в фоновом потоке.
     * @param protocolOverride номер протокола от выбранного мотора; null — из настроек приложения
     */
    fun connect(context: Context? = null, protocolOverride: Int? = null) {
        DebugLog.i("OBD connect via ${transport.javaClass.simpleName}")
        if (context != null) applyPidSet(if (Features.EXTENDED_PIDS) PidSets.selected(context) else null)
        transport.connect()
        val demo = transport is DemoTransport
        sendElmBaseInit(demo)
        applyProtocol(context, protocolOverride)
        sendCommand("ATST96")
        selectModule(currentModule)
        activeProfile?.let { applyProfileHeaders(it) }
        applyInit(context)
        // ELM определяет протокол только на первом OBD-запросе: сразу после ATSP0
        // клон отдаёт «A0». Без этого универсальный путь не знает, CAN это или K-line.
        refreshProtocolLock()
        DebugLog.i("OBD init done, module=${currentModule.id} proto=${lockedProtocol ?: "?"}")
        // Паспорт адаптера в логе: по нему сразу видно клон/версию и питание шины.
        if (!demo) adapterStateLine()
    }

    /**
     * PSA режим: база ELM без ATSP0 / 0100 / refreshProtocolLock.
     * Канал (ATV/ATSP6 или KWP) задаёт [applyPsaChannel] в bootstrap.
     */
    fun connectForPsaMode(context: Context? = null) {
        DebugLog.i("PSA mode connect via ${transport.javaClass.simpleName}")
        if (context != null) applyPidSet(if (Features.EXTENDED_PIDS) PidSets.selected(context) else null)
        transport.connect()
        val demo = transport is DemoTransport
        // Как reference: короткая пауза после BT, затем ATZ…ATAL без автопротокола.
        if (!demo) Thread.sleep(1000)
        sendElmBaseInit(demo)
        lockedProtocol = null
        psaChannel = null
        pidHeaderOverride = null
        DebugLog.i("PSA mode ELM base init done (без ATSP0/0100)")
        if (!demo) adapterStateLine()
    }

    private fun sendElmBaseInit(demo: Boolean) {
        sendCommand("ATZ", timeoutMs = if (demo) 800 else 3000)
        Thread.sleep(if (demo) 200 else 1500)
        sendCommand("ATWS", timeoutMs = if (demo) 400 else 2000)
        sendCommand("ATD")
        sendCommand("ATE0")
        sendCommand("ATL0")
        sendCommand("ATS0")
        sendCommand("ATH0")
        sendCommand("ATAL")
    }

    /**
     * Строка инициализации ELM327 (справочник / набор PID / своя).
     * Идёт после штатных AT-команд: пресет вправе переопределить протокол и заголовок.
     */
    private fun applyInit(context: Context?) {
        val cmds = if (context == null || !Features.EXTENDED_PIDS) emptyList() else
            ElmInitCatalog.commands(context, activePidSet?.initString)
        initCommands = cmds
        if (cmds.isEmpty()) return
        DebugLog.i("init sequence: ${cmds.joinToString(" ")}")
        runInitCommands(cmds)
    }

    /** Прогон AT-последовательности (используется и после soft-reconnect). */
    fun runInitCommands(cmds: List<String>) {
        if (!transport.isConnected) return
        cmds.forEach { cmd ->
            val answer = sendCommand(cmd, timeoutMs = 1500)
            DebugLog.d("init $cmd → $answer")
        }
        pidHeaderOverride = null
    }

    /**
     * Протокол из настроек приложения либо автоопределение адаптером.
     * Без [context] (демо-режим, тесты) используется ATSP0.
     */
    private fun applyProtocol(context: Context?, protocolOverride: Int? = null) {
        if (context == null) {
            sendCommand("ATSP0")
            lockProtocolFromAdapter()
            return
        }
        val protocolId = if (Features.EXTENDED_PIDS) {
            protocolOverride ?: AppPrefs.elmProtocolId(context)
        } else {
            ProtocolCatalog.AUTO
        }
        val chosen = ProtocolCatalog.byId(context, protocolId)
        sendCommand(chosen.selectCommand())
        if (chosen.isAuto) {
            lockProtocolFromAdapter()
        } else {
            DebugLog.i("ELM protocol: ${if (protocolOverride != null) "из выбора мотора" else "ручной выбор"} — ${chosen.label}")
            lockProtocolFromAdapter(fallback = chosen.id.toString())
        }
    }

    private fun lockProtocolFromAdapter(fallback: String? = null) {
        val raw = sendCommand("ATDPN", timeoutMs = 800)
        lockedProtocol = ObdParsers.parseProtocolNumber(raw) ?: fallback
        if (lockedProtocol != null) {
            DebugLog.i("Protocol locked: ATSP${lockedProtocol}")
        } else {
            DebugLog.d("ATDPN: $raw (не зафиксирован)")
        }
    }

    /**
     * Дозафиксировать протокол, когда адаптер уже выбрал его по первому OBD-ответу.
     * Вызывать после connect и перед PSA-автодетектом: по протоколу выбирается
     * CAN-канал (6A8) или K-line (8110F1) — см. [PsaChannels].
     */
    fun refreshProtocolLock() {
        if (!transport.isConnected || !lockedProtocol.isNullOrBlank()) return
        sendCommand("0100", timeoutMs = 1500)
        lockProtocolFromAdapter()
    }

    fun clearProfile() {
        activeProfile = null
        profilePids = emptyList()
        profileCanFilter = false
    }

    /**
     * @param enableCanFilter true только если UDS/Mode22 реально ответил — иначе без ATCRA.
     */
    fun applyProfile(profile: EcuProfile?, enableCanFilter: Boolean = false) {
        activeProfile = profile
        profilePids = profile?.pids.orEmpty()
        profileCanFilter = enableCanFilter && !profile?.responseFilter.isNullOrBlank()
        DebugLog.i(
            "ECU profile=${profile?.id ?: "none"} pids=${profilePids.size} " +
                "canFilter=$profileCanFilter"
        )
        if (profile != null && transport.isConnected) {
            applyProfileHeaders(profile)
            if (profile.initSequence.isNotEmpty()) {
                DebugLog.i("profile init: ${profile.initSequence.joinToString(" ")}")
                runInitCommands(profile.initSequence)
            }
        }
    }

    /**
     * ATSH профиля — только если не затираем другой блок / broadcast.
     * ATCRA — только при [profileCanFilter].
     */
    fun applyProfileHeaders(profile: EcuProfile) {
        if (!transport.isConnected) return
        if (profile.requestHeader.isBlank()) return
        if (isBroadcastModule()) {
            DebugLog.d("Skip profile headers: broadcast module")
            return
        }
        val modH = currentModule.requestHeader
        if (modH.isNotBlank() && !modH.equals(profile.requestHeader, ignoreCase = true)) {
            DebugLog.d("Skip profile headers: module ATSH=$modH ≠ ${profile.requestHeader}")
            return
        }
        pidHeaderOverride = null
        sendCommand("ATAR")
        sendCommand("ATSH${profile.requestHeader}")
        if (profileCanFilter && !profile.responseFilter.isNullOrBlank()) {
            sendCommand("ATCRA${profile.responseFilter}")
            DebugLog.i("Profile headers ATSH=${profile.requestHeader} CRA=${profile.responseFilter}")
        } else {
            DebugLog.i("Profile headers ATSH=${profile.requestHeader} (без ATCRA)")
        }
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
     * @param preferredProfileId профиль выбранного концерна (если VIN не сматчился)
     */
    fun detectEcu(
        context: Context,
        preferHeader: String = "7E0",
        preferredProfileId: String? = null
    ): EcuDetectResult {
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

            // PSA OEM-проба: 22F080/22F0FE на 7DF, без ATCRA.
            // Не включает profileCanFilter — это не стандартный UDS + фильтр 7E8.
            var psaOemOk = false
            val wantPsaProbe = preferredProfileId?.contains("psa", ignoreCase = true) == true ||
                PsaOemCatalog.looksLikePsaVin(vin)
            if (wantPsaProbe) {
                sendCommand("ATAR")
                sendCommand("ATSH7DF")
                for (cmd in listOf("22F080", "22F0FE")) {
                    val hex = sendCommand(cmd, timeoutMs = 1500).replace(" ", "").uppercase()
                    val expect = "62" + cmd.substring(2)
                    if (hex.contains(expect) && !hex.contains("NODATA") && !hex.contains("ERROR") &&
                        !hex.contains("7F22")
                    ) {
                        psaOemOk = true
                        notes += "PSA OEM OK: $cmd (7DF)"
                        break
                    }
                }
                if (!psaOemOk) notes += "PSA OEM 22F080/FE: нет ответа"
            }

            var profile = EcuProfiles.matchByVin(context, vin)
            if (profile == null && !preferredProfileId.isNullOrBlank()) {
                profile = EcuProfiles.byId(context, preferredProfileId)
                if (profile != null) notes += "Профиль по марке: ${profile.title}"
            }
            if (profile == null && psaOemOk) {
                profile = EcuProfiles.byId(context, "psa_diesel")
                if (profile != null) notes += "Профиль PSA по OEM 22F080/FE"
            }
            if (profile == null && udsOk) {
                profile = EcuProfiles.byId(context, "generic_uds")
                notes += "Профиль: generic_uds (по Mode 22)"
            } else if (profile != null && notes.none { it.startsWith("Профиль") }) {
                notes += "Профиль по VIN: ${profile.title}"
            } else if (profile == null) {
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

            // PID профиля берём всегда; ATCRA — только при живом UDS (клон + слепой CRA = обрыв)
            if (profile != null && !udsOk) {
                notes += "ATCRA отключён: UDS не подтверждён (безопасно для клона)"
            }
            applyProfile(profile, enableCanFilter = udsOk)
            return EcuDetectResult(vin, profile, udsOk, notes)
        } finally {
            selectModule(prev)
            // не затираем ATSH модуля профилем, если блок другой / broadcast
            activeProfile?.let { applyProfileHeaders(it) }
        }
    }

    fun disconnect() {
        psaChannel = null
        hardRecoverStreak = 0
        transport.disconnect()
    }

    /**
     * Одна попытка soft-reconnect (не для Demo).
     * Живой сокет — только recover + re-init AT, без teardown.
     * Мёртвый — disconnect → sleep → connect → re-init.
     * @return true если транспорт снова жив и init прошёл.
     */
    @Synchronized
    fun trySoftReconnect(): Boolean {
        if (transport is DemoTransport) return false
        return try {
            if (transport.isConnected) {
                DebugLog.w("OBD soft-reconnect (live socket): recover + reinit")
                recoverElmPrompt()
                reinitSessionAfterReconnect()
                val ok = transport.isConnected
                DebugLog.i("OBD soft-reconnect live ${if (ok) "OK" else "FAIL"}")
                return ok
            }
            DebugLog.w("OBD soft-reconnect (dead socket)…")
            try {
                transport.disconnect()
            } catch (_: Exception) {
            }
            // Classic SPP часто не открывается сразу после close()
            Thread.sleep(800)
            transport.connect()
            reinitSessionAfterReconnect()
            val ok = transport.isConnected
            DebugLog.i("OBD soft-reconnect ${if (ok) "OK" else "FAIL"}")
            ok
        } catch (e: Exception) {
            DebugLog.e("softReconnect", e)
            false
        }
    }

    /** Re-init без ATZ: echo/protocol/timeout/module (после soft-reconnect). */
    private fun reinitSessionAfterReconnect() {
        sendCommand("ATE0", timeoutMs = 1500)
        sendCommand("ATL0")
        sendCommand("ATS0")
        sendCommand("ATH0")
        sendCommand("ATAL")
        val proto = lockedProtocol
        if (!proto.isNullOrBlank() && proto != "0") {
            sendCommand("ATSP$proto")
        } else {
            sendCommand("ATSP0")
            lockProtocolFromAdapter()
        }
        sendCommand("ATST96")
        selectModule(currentModule)
        activeProfile?.let { applyProfileHeaders(it) }
        if (initCommands.isNotEmpty()) runInitCommands(initCommands)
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
        pidHeaderOverride = null
        // Явный переход на OBD-адресацию: OEM-канал PSA больше не активен
        psaChannel = null
        if (!transport.isConnected) return "not connected"
        val log = StringBuilder()
        // ATAR сбрасывает ATCRA — важно при уходе с профиля/ECM на broadcast
        sendCommand("ATAR").also { log.append("ATAR: $it; ") }
        if (module.requestHeader.isNotBlank()) {
            sendCommand("ATSH${module.requestHeader}").also { log.append("ATSH: $it; ") }
        }
        if (!module.responseFilter.isNullOrBlank()) {
            sendCommand("ATCRA${module.responseFilter}").also { log.append("ATCRA: $it") }
        } else {
            log.append("CRA: cleared")
        }
        return log.toString().trim()
    }

    @Volatile
    private var consecutiveFailures = 0

    /** После таймаута/ERROR — drain перед следующей командой (не перед каждым PID). */
    @Volatile
    private var drainBeforeNext = false

    /** После пустого ответа / таймаута без «>» — recover prompt перед следующей командой. */
    @Volatile
    private var recoverBeforeNext = false

    /** Разбудить клон после зависания (нет «>»). */
    private fun recoverElmPrompt(): Boolean {
        return try {
            val r = sendCommand("AT", timeoutMs = 600)
            r.contains("OK", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    /** Жёсткий вывод адаптера из клина: STOPPED/? подряд → ATD + ATWS и заново режим. */
    private fun hardRecover() {
        if (!transport.isConnected) return
        val now = System.currentTimeMillis()
        // Если восстановление не помогает (не тот протокол / нет питания), не крутим его
        // каждые 3 секунды: в логе это выглядит как бесконечный ATSP-цикл.
        if (now - hardRecoverAt < 60_000L && hardRecoverStreak >= 3) {
            DebugLog.w(
                "ELM: восстановление не помогает ($hardRecoverStreak подряд) — " +
                    "проверьте протокол и питание, повтор через минуту"
            )
            hardRecoverAt = now
            return
        }
        if (now - hardRecoverAt > 60_000L) hardRecoverStreak = 0
        hardRecoverAt = now
        hardRecoverStreak++
        DebugLog.w("ELM: похоже, завис (STOPPED/?) → ATD + ATWS")
        try {
            transport.write("ATD\r".toByteArray(Charsets.US_ASCII))
            Thread.sleep(120)
            drainRx(120)
            transport.write("ATWS\r".toByteArray(Charsets.US_ASCII))
            Thread.sleep(1200)
            drainRx(200)
        } catch (e: Exception) {
            DebugLog.e("hardRecover", e)
            return
        }
        try {
            sendCommand("ATE0")
            sendCommand("ATL0")
            sendCommand("ATS0")
            sendCommand("ATH0")
            // ATD сбрасывает ATAL и протокол — без них OEM-мультикадры и PSA-канал ломаются
            sendCommand("ATAL")
            val channel = psaChannel
            if (channel != null) {
                applyPsaChannel(channel)
            } else {
                restoreObdProtocol()
                selectModule(currentModule)
                activeProfile?.let { applyProfileHeaders(it) }
            }
            DebugLog.w("ELM: восстановлен, module=${currentModule.id} proto=${lockedProtocol ?: "?"}")
        } catch (e: Exception) {
            DebugLog.e("hardRecover restore", e)
        }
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
            drainBeforeNext = true
            return "ERROR"
        }
        val trimmed = cmd.trim()
        // Recover/drain только перед «боевой» командой; сам AT-recover не зацикливаем
        if (recoverBeforeNext && !trimmed.equals("AT", ignoreCase = true)) {
            recoverBeforeNext = false
            recoverElmPrompt()
            if (!transport.isConnected) {
                drainBeforeNext = true
                return "ERROR"
            }
        }
        if (drainBeforeNext) {
            drainBeforeNext = false
            drainRx()
        }
        DebugLog.tx(trimmed)
        val t0 = System.currentTimeMillis()
        try {
            transport.write((trimmed + "\r").toByteArray(Charsets.US_ASCII))
        } catch (e: Exception) {
            DebugLog.e("sendCommand write", e)
            drainBeforeNext = true
            if (!trimmed.equals("AT", ignoreCase = true)) recoverBeforeNext = true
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
        val gotPrompt = raw.contains(">")
        if (raw.isBlank() && !transport.isConnected) {
            DebugLog.w("sendCommand($trimmed): empty + link down")
            drainBeforeNext = true
            return "ERROR"
        }
        val cleaned = sanitizeResponse(raw, trimmed)
        // Таймаут без «>» / ERROR / клин адаптера (STOPPED, ?, BUS INIT) → recover перед следующей
        val wedged = cleaned.equals("ERROR", ignoreCase = true) ||
            cleaned.equals("?", ignoreCase = false) ||
            containsWedgeToken(cleaned) ||
            cleaned.isBlank()
        val needsRecover = !gotPrompt || wedged
        if (needsRecover) {
            drainBeforeNext = true
            // Явно сказать, ПОЧЕМУ данных нет: «BUSINIT:»/«STOPPED» — это не пустой ответ ЭБУ.
            val token = wedgeToken(cleaned)
            if (token != null) {
                val now = System.currentTimeMillis()
                if (token != lastWedgedToken || now - lastWedgedAt > 5_000L) {
                    lastWedgedToken = token
                    lastWedgedAt = now
                    DebugLog.w(
                        "шина: «$token» на $trimmed — адаптер не инициализировал шину " +
                            "(не тот ATSP / нет ответа ЭБУ), это не «нет данных»"
                    )
                }
            }
            if (!trimmed.equals("AT", ignoreCase = true)) {
                consecutiveFailures++
                recoverBeforeNext = true
                if (consecutiveFailures >= 2) {
                    consecutiveFailures = 0
                    hardRecover()
                }
            }
        } else {
            consecutiveFailures = 0
            hardRecoverStreak = 0
        }
        DebugLog.rx(cleaned.ifBlank { "(empty raw=${raw.take(80)})" })
        DebugLog.d("cmd ${trimmed}: ${System.currentTimeMillis() - t0} ms")
        return cleaned
    }

    /**
     * Ответ, который нельзя считать данными: адаптер не смог инициализировать шину
     * (`BUS INIT: …` при ATS0 превращается в `BUSINIT:`), буфер переполнен и т.п.
     * Раньше `BUSINIT:` доходил до декодеров как «данные» → NODATA без причины в логе.
     */
    internal fun containsWedgeToken(resp: String): Boolean = wedgeToken(resp) != null

    /** Какой именно маркер сбоя нашёлся — для лога («BUSINIT», «STOPPED»…). */
    internal fun wedgeToken(resp: String): String? {
        val up = resp.replace(" ", "").uppercase()
        return WEDGE_TOKENS.firstOrNull { up.contains(it) }
    }

    private fun sanitizeResponse(raw: String, cmd: String): String {
        var s = raw
            .replace(">", "")
            .replace("SEARCHING...", "", ignoreCase = true)
            .replace("BUS INIT: OK", "", ignoreCase = true)
            .replace("BUS INIT:ERROR", "", ignoreCase = true)
        s = stripElmFraming(s)
        s = s.replace("\r", "")
            .replace("\n", "")
            .replace("\t", "")
            .replace(" ", "")
        // Снимаем только echo-префикс (ATE1). Глобальный replace коротких Mode-команд
        // ("03"/"07"/"0A") ломает hex DTC: count/байты кодов совпадают с cmd.
        if (s.startsWith(cmd, ignoreCase = true)) {
            s = s.substring(cmd.length)
        }
        return s.trim()
    }

    /**
     * Многокадровый ответ ELM (ATH0) выглядит так:
     * ```
     * 014
     * 0: 61 C0 80 01 12 34 56 78
     * 1: 9A BC ...
     * ```
     * Строка PCI («014») и префиксы «0:», «1:» — не данные: без них hex-строка
     * смещается и срезы OEM-карт (hexStart/hexEnd) попадают не туда.
     */
    internal fun stripElmFraming(raw: String): String {
        // ELM327 разделяет строки и \r, и \r\n — без нормализации PCI-строка
        // и префиксы «0:» попадали в hex и сдвигали разбор DTC/кадров.
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        if (!normalized.contains('\n')) return raw
        val lines = normalized.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 2) return raw
        val numbered = Regex("^([0-9A-Fa-f]):\\s*(.*)$")
        val pci = Regex("^[0-9A-Fa-f]{1,3}$")
        val out = ArrayList<String>(lines.size)
        lines.forEachIndexed { idx, line ->
            val m = numbered.matchEntire(line)
            when {
                m != null -> out += m.groupValues[2]
                idx == 0 && pci.matches(line) -> Unit   // PCI первого кадра
                else -> out += line
            }
        }
        return out.joinToString("\n")
    }

    fun decodeDtc(twoBytes: Int): String = ObdParsers.decodeDtc(twoBytes)

    private fun isBroadcastModule(): Boolean =
        currentModule.requestHeader.equals("7DF", ignoreCase = true) ||
            currentModule.id.equals("broadcast", ignoreCase = true)

    /**
     * Для broadcast временно уходим на физический 7E0 без ATCRA профиля,
     * затем восстанавливаем модуль (ATAR очищает фильтр).
     */
    private fun <T> withPhysicalEcmForDtc(block: () -> T): T {
        if (!isBroadcastModule()) return block()
        DebugLog.w("DTC: broadcast 7DF → временно ATSH7E0 (без ATCRA)")
        val prev = currentModule
        return try {
            sendCommand("ATAR")
            sendCommand("ATSH7E0")
            block()
        } finally {
            selectModule(prev)
            activeProfile?.let { applyProfileHeaders(it) }
        }
    }

    private fun readDtcMode(mode: String, positiveSid: String, timeoutMs: Long = 2000): List<String> =
        withObdBus {
            val physical = withPhysicalEcmForDtc {
                ObdParsers.parseDtcPayload(sendCommand(mode, timeoutMs), positiveSid)
            }
            if (!isBroadcastModule()) return@withObdBus physical
            // withPhysicalEcmForDtc уже вернул broadcast-заголовок 7DF: функциональный
            // запрос собирает коды всех ответивших ЭБУ, а не только ECM.
            val functional = ObdParsers.parseDtcPayload(
                sendCommand(mode, timeoutMs),
                positiveSid
            )
            (physical + functional).distinct()
        }

    /** DTC и Mode 01 живут на штатной OBD-адресации — с OEM-канала PSA уходим и возвращаемся. */
    @Synchronized
    fun readDtcs(): List<String> = readDtcMode("03", "43")

    @Synchronized
    fun readPendingDtcs(): List<String> = readDtcMode("07", "47")

    /**
     * Permanent DTC (Mode 0A). Короткий таймаут + AT-recover:
     * на клонах v1.5 0A часто зависает без «>» (в логе ~52 с тишины).
     */
    @Synchronized
    fun readPermanentDtcs(): List<String> = withObdBus {
        withPhysicalEcmForDtc {
            val raw = sendCommand("0A", timeoutMs = 1200)
            val up = raw.uppercase()
            if (raw.isBlank() || up.contains("ERROR") ||
                (!up.contains("4A") && !up.contains("NODATA") && !up.contains("?"))
            ) {
                DebugLog.w("Mode 0A: слабый ответ «$raw» — recover ELM")
                recoverElmPrompt()
            }
            ObdParsers.parseDtcPayload(raw, "4A")
        }
    }

    /** Clear по OBD (Mode 04) — на активном канале: OEM-канал PSA тоже принимает 04. */
    @Synchronized
    fun clearDtcs(): String = sendCommand("04")

    data class DtcClearResult(val accepted: Boolean, val raw: String)

    /** Сброс DTC с проверкой ответа ЭБУ; в broadcast пробует и функциональный 7DF, и физический 7E0. */
    @Synchronized
    fun clearDtcsConfirmed(): DtcClearResult = withObdBus {
        var raw = clearDtcs()
        if (!isDtcClearAccepted(raw) && isBroadcastModule()) {
            raw = withPhysicalEcmForDtc { sendCommand("04", timeoutMs = 2000) }
        }
        DtcClearResult(isDtcClearAccepted(raw), raw)
    }

    private fun isDtcClearAccepted(raw: String): Boolean {
        val up = raw.uppercase().replace(" ", "")
        return up.contains("44") &&
            !up.contains("NODATA") && !up.contains("ERROR") && !up.contains("STOPPED") && !up.contains("?")
    }

    data class PsaClearResult(
        val mode04: String,
        val uds: String,
        val accepted: Boolean
    )

    /**
     * Диагностическая сессия PSA: `81` (wake) + `1003` (CAN/UDS) или `10A4`/`10C0` (KWP).
     * Вызывать сразу после [applyPsaChannel], до identify / чтения Mode 21/22.
     * На OBD-канале (7DF/7E0) сессию не открываем.
     */
    fun enterPsaDiagnosticSession(channel: PsaChannel? = psaChannel): String {
        val target = channel ?: psaChannel ?: return ""
        if (target.isObd) return ""
        // Reference: 81 до StartDiagnosticSession.
        try {
            sendCommand("81", timeoutMs = 1500)
        } catch (_: Exception) {
        }
        // CAN: 1003 часто даёт 7F1012 (лог #8) — пробуем запасные уровни как на KWP.
        val cmds = if (target.isCan) listOf("1003", "10C0", "10A4") else listOf("10A4", "10C0")
        var last = ""
        for (cmd in cmds) {
            last = try {
                sendCommand(cmd, timeoutMs = 1500)
            } catch (_: Exception) {
                ""
            }
            val up = last.uppercase().replace(" ", "")
            // 50xx — положительный ответ на StartDiagnosticSession
            if (up.contains("50") && !up.contains("NODATA") && !up.contains("7F")) {
                DebugLog.i("PSA сессия $cmd на ${target.label}: ${last.take(40)}")
                return last
            }
            if (up.contains("7F")) {
                DebugLog.d("PSA сессия $cmd отказ: ${last.take(40)}")
            }
        }
        DebugLog.d(
            "PSA сессия на ${target.label}: без подтверждения (${cmds.joinToString("/")}) → ${last.take(40)}"
        )
        return last
    }

    /**
     * Сброс DTC на шине PSA: сессия + OBD Mode 04 и UDS ClearDiagnosticInformation (14FFFFFF).
     * Работает на OEM-канале ЭБУ (10A4 для KWP / 1003 для CAN), затем
     * возвращает штатную адресацию.
     * accepted — ЭБУ подтвердил хотя бы одну команду (44 или 54).
     */
    fun clearPsaDtcs(channel: PsaChannel? = null): PsaClearResult {
        preparePsaOemBus(channel)
        val target = psaChannel
        val session = try {
            if (target == null) "" else enterPsaDiagnosticSession(target)
        } catch (_: Exception) {
            ""
        }
        val mode04: String
        val uds: String
        try {
            mode04 = clearDtcs()
            uds = sendCommand("14FFFFFF", timeoutMs = 2000)
        } finally {
            restoreObdBusAfterPsa()
        }
        val up04 = mode04.uppercase().replace(" ", "")
        val up14 = uds.uppercase().replace(" ", "")
        val accepted = (up04.contains("44") && !up04.contains("NODATA")) ||
            (up14.contains("54") && !up14.contains("NODATA"))
        DebugLog.i(
            "PSA сброс DTC на ${target?.label ?: "OBD"}: session=${session.take(12)} " +
                "04=${mode04.take(20)} 14=${uds.take(20)}"
        )
        return PsaClearResult(mode04, uds, accepted)
    }

    @Synchronized
    fun readMilStatus(): Pair<Boolean, Int> = withObdBus {
        val hex = sendCommand("0101").replace(" ", "")
        val idx = hex.indexOf("4101")
        if (idx < 0) return@withObdBus false to 0
        val a = hex.substring(idx + 4, idx + 6).toIntOrNull(16) ?: return@withObdBus false to 0
        ((a and 0x80) != 0) to (a and 0x7F)
    }

    data class DtcSnapshot(
        val milOn: Boolean,
        val milCount: Int,
        val stored: List<String>,
        val pending: List<String>,
        val permanent: List<String>
    )

    /** Чтение MIL + 03/07/0A одной операцией: опрос датчиков не вклинится между командами. */
    @Synchronized
    fun readDtcSnapshot(): DtcSnapshot {
        val (mil, count) = readMilStatus()
        val stored = readDtcs()
        val pending = readPendingDtcs()
        val permanent = try {
            readPermanentDtcs()
        } catch (_: Exception) {
            emptyList()
        }
        return DtcSnapshot(mil, count, stored, pending, permanent)
    }

    /** VIN (Mode 09 PID 02), если ЭБУ отвечает. */
    @Synchronized
    fun readVin(): String? = withObdBus {
        val raw = sendCommand("0902", timeoutMs = 3000)
        ObdParsers.parseVinPayload(raw)
    }

    /**
     * Тип топлива (Mode 01 PID 0x51): "petrol", "diesel" или null.
     * Помогает сузить выбор мотора, когда пользователь его не знает.
     */
    @Synchronized
    fun readFuelType(): String? = withObdBus {
        val raw = try {
            sendCommand("0151", timeoutMs = 2000)
        } catch (_: Exception) {
            return@withObdBus null
        }
        ObdParsers.fuelTypeFromPid51(raw)
    }

    data class ServiceResult(
        val ok: Boolean,
        val title: String,
        val report: String,
        val raw: String = ""
    )

    /** Выполнить сервисную процедуру на текущем блоке. */
    fun runService(proc: ServiceProcedure): ServiceResult {
        DebugLog.i("Service ${proc.id} on ${currentModule.id}")
        return try {
            when (proc.action) {
                ServiceAction.FREEZE_FRAME -> runFreezeFrame(proc)
                ServiceAction.READINESS -> runReadiness(proc)
                ServiceAction.MODE06 -> runMode06(proc)
                ServiceAction.PERMANENT_DTC -> runPermanent(proc)
                ServiceAction.VEHICLE_INFO -> runVehicleInfo(proc)
                ServiceAction.MODE08_EVAP -> runMode08(proc, "0801")
                ServiceAction.ACT_EVAP_PURGE -> runMode08(proc, "0802")
                ServiceAction.ACTUATOR -> runActuator(proc)
                ServiceAction.RESET_THROTTLE_ADAPT -> runOemReset(
                    proc,
                    listOf("14FFFFFF", "3101F001", "3101F000", "2EF00100")
                )
                ServiceAction.RESET_FUEL_TRIM -> runOemReset(
                    proc,
                    listOf("14FFFFFF", "3101F010", "3101F011")
                )
                ServiceAction.RESET_MISFIRE_LEARN -> runOemReset(
                    proc,
                    listOf("3101F020", "3101F021", "14FFFFFF")
                )
                ServiceAction.RESET_ECU_LEARNING -> runOemReset(
                    proc,
                    listOf("14FFFFFF", "04", "3101FF00")
                )
                ServiceAction.RESET_TCM_ADAPT -> runOemReset(
                    proc,
                    listOf("14FFFFFF", "3101A001", "3101A000")
                )
                ServiceAction.ABS_SERVICE_INFO -> {
                    val ping = sendCommand("0142", timeoutMs = 1200)
                    ServiceResult(
                        ok = true,
                        title = proc.title,
                        report = buildString {
                            appendLine("Связь с блоком: ATSH ${currentModule.requestHeader}")
                            appendLine(
                                if (ping.contains("4142", true) || ping.contains("62", true)) {
                                    "Ответ на пробу напряжения: есть"
                                } else {
                                    "Проба PID: $ping"
                                }
                            )
                            appendLine()
                            appendLine("Вакуумизация/заполнение контура АБС и запись")
                            appendLine("размерности шин на ВАЗ обычно требуют OpenDiag")
                            appendLine("или дилерский сканер (не стандартный Mode 01-09).")
                            if (proc.warning.isNotBlank()) appendLine().appendLine("⚠ ${proc.warning}")
                        }.trim(),
                        raw = ping
                    )
                }
            }
        } catch (e: Exception) {
            DebugLog.e("runService ${proc.id}", e)
            ServiceResult(false, proc.title, "Ошибка: ${e.message}")
        }
    }

    private fun runFreezeFrame(proc: ServiceProcedure): ServiceResult {
        val dtcRaw = sendCommand("0202", timeoutMs = 2000)
        val freezePids = listOf(
            "020C" to "RPM",
            "020D" to "Скорость",
            "0205" to "ОЖ °C",
            "020B" to "MAP",
            "0211" to "Дроссель %",
            "0104" to "Нагрузка %" // fallback if 02xx empty — skip, keep 02 only
        ).filter { it.first.startsWith("02") }
        val values = mutableListOf<Pair<String, String>>()
        freezePids.forEach { (cmd, name) ->
            val def = when (cmd) {
                "020C" -> PidDef(cmd, name, "RPM", 2, PidDef.Decode.MODE01) {
                    (it.getOrElse(0) { 0 } * 256 + it.getOrElse(1) { 0 }) / 4.0
                }
                "020D" -> PidDef(cmd, name, "км/ч", 1, PidDef.Decode.MODE01) {
                    it.getOrElse(0) { 0 }.toDouble()
                }
                "0205" -> PidDef(cmd, name, "°C", 1, PidDef.Decode.MODE01) {
                    it.getOrElse(0) { 0 } - 40.0
                }
                "020B" -> PidDef(cmd, name, "кПа", 1, PidDef.Decode.MODE01) {
                    it.getOrElse(0) { 0 }.toDouble()
                }
                "0211" -> PidDef(cmd, name, "%", 1, PidDef.Decode.MODE01) {
                    it.getOrElse(0) { 0 } * 100.0 / 255.0
                }
                else -> return@forEach
            }
            // Mode 02 ответы: 42xx вместо 41xx
            val hex = sendCommand(cmd, timeoutMs = 1200).replace(" ", "").uppercase()
            val expect = "42" + cmd.substring(2).uppercase()
            val idx = hex.indexOf(expect)
            if (idx < 0 || hex.contains("NODATA")) return@forEach
            val start = idx + expect.length
            val need = def.bytes
            if (start + need * 2 > hex.length) return@forEach
            val bytes = (0 until need).map {
                hex.substring(start + it * 2, start + it * 2 + 2).toIntOrNull(16) ?: return@forEach
            }
            val v = def.formula(bytes) ?: return@forEach
            values += name to "${"%.1f".format(v)} ${def.unit}".trim()
        }
        val report = ObdParsers.parseFreezeFrame(dtcRaw, values)
        val ok = !dtcRaw.uppercase().contains("NODATA") || values.isNotEmpty()
        return ServiceResult(ok, proc.title, report, dtcRaw)
    }

    private fun runReadiness(proc: ServiceProcedure): ServiceResult {
        val raw = sendCommand("0101", timeoutMs = 2000)
        val r = ObdParsers.parseReadiness(raw)
        return if (r == null) {
            ServiceResult(false, proc.title, "Нет ответа 0101\n$raw", raw)
        } else {
            ServiceResult(true, proc.title, r.lines.joinToString("\n"), raw)
        }
    }

    private fun runMode06(proc: ServiceProcedure): ServiceResult {
        // Запрос «все поддерживаемые» — на CAN часто 0600 или просто 06
        val raw = sendCommand("06", timeoutMs = 3500)
        val alt = if (raw.uppercase().contains("NODATA")) sendCommand("0600", timeoutMs = 2500) else raw
        val report = ObdParsers.summarizeMode06(alt)
        val ok = !alt.uppercase().contains("NODATA")
        return ServiceResult(ok, proc.title, report + warnSuffix(proc), alt)
    }

    private fun runPermanent(proc: ServiceProcedure): ServiceResult {
        val codes = readPermanentDtcs()
        val report = if (codes.isEmpty()) {
            "Permanent DTC: нет (или ЭБУ не поддерживает Mode 0A)"
        } else {
            "Permanent DTC (${codes.size}):\n" + codes.joinToString("\n") { "• $it" }
        }
        return ServiceResult(true, proc.title, report)
    }

    private fun runVehicleInfo(proc: ServiceProcedure): ServiceResult {
        val cal = sendCommand("0904", timeoutMs = 2500)
        val cvn = sendCommand("0906", timeoutMs = 2500)
        val vin = try { readVin() } catch (_: Exception) { null }
        val report = buildString {
            appendLine("VIN: ${vin ?: "—"}")
            appendLine("CALID (0904): ${summarizeAsciiOrHex(cal, "4904")}")
            appendLine("CVN (0906): ${summarizeAsciiOrHex(cvn, "4906")}")
        }.trim()
        val ok = !cal.uppercase().contains("NODATA") || vin != null
        return ServiceResult(ok, proc.title, report, "$cal | $cvn")
    }

    private fun summarizeAsciiOrHex(raw: String, marker: String): String {
        val hex = raw.replace(" ", "").uppercase()
        if (hex.contains("NODATA") || hex.contains("ERROR")) return "нет данных"
        val idx = hex.indexOf(marker.uppercase())
        val data = if (idx >= 0) hex.substring(idx + marker.length) else hex
        val ascii = buildString {
            var i = 0
            while (i + 1 < data.length) {
                val b = data.substring(i, i + 2).toIntOrNull(16) ?: break
                i += 2
                if (b in 32..126) append(b.toChar())
            }
        }.trim()
        return ascii.ifBlank { data.take(48) }
    }

    /**
     * Короткий тест исполнительного механизма.
     * Сессия 10 03 (если нет — 10 C0), первая принятая команда включения,
     * пауза, затем стоп и возврат в 10 01 даже при отказе ЭБУ.
     */
    private fun runActuator(proc: ServiceProcedure): ServiceResult {
        val lines = mutableListOf<String>()
        var started: String? = null
        try {
            val ext = sendSafe("1003", 1500)
            lines += trace("1003", ext)
            if (!sessionAccepted(ext)) {
                lines += trace("10C0", sendSafe("10C0", 1500))
            }
            for (cmd in proc.startCommands) {
                val raw = sendSafe(cmd, 2000)
                lines += trace(cmd, raw)
                if (actuatorAccepted(cmd, raw)) {
                    started = cmd
                    break
                }
            }
            if (started != null && proc.holdMs > 0) {
                lines += "Удержание ${proc.holdMs} мс"
                try {
                    Thread.sleep(proc.holdMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        } finally {
            for (cmd in proc.stopCommands) {
                lines += trace("стоп $cmd", sendSafe(cmd, 1500))
            }
            lines += trace("1001", sendSafe("1001", 1200))
        }
        val report = buildString {
            if (started != null) {
                appendLine("ЭБУ принял включение ($started). Слушайте щелчок или смотрите механизм.")
            } else {
                appendLine("ЭБУ не подтвердил включение (NO DATA или 7F). Механизм не удерживался.")
            }
            appendLine()
            lines.forEach { appendLine(it) }
            append(warnSuffix(proc))
        }.trim()
        return ServiceResult(started != null, proc.title, report, lines.joinToString(" | "))
    }

    private fun sendSafe(cmd: String, timeoutMs: Long): String =
        try {
            sendCommand(cmd, timeoutMs = timeoutMs)
        } catch (e: Exception) {
            "ERROR ${e.message}"
        }

    private fun trace(cmd: String, raw: String): String =
        "$cmd → ${raw.replace("\n", " ").take(80).ifBlank { "(пусто)" }}"

    private fun sessionAccepted(raw: String): Boolean {
        val up = raw.uppercase().replace(" ", "")
        return up.contains("50") && !up.contains("7F") && !up.contains("NODATA") && !up.contains("ERROR")
    }

    /** Положительный ответ: 48 (Mode 08), 6F (2F), 71 (31). Отказ 7F не считается включением. */
    private fun actuatorAccepted(cmd: String, raw: String): Boolean {
        val up = raw.uppercase().replace(" ", "")
        if (up.isBlank() || up.contains("NODATA") || up.contains("ERROR") || up.contains("7F")) return false
        val marker = when {
            cmd.startsWith("08") -> "48"
            cmd.startsWith("2F") -> "6F"
            cmd.startsWith("31") -> "71"
            cmd.startsWith("30") -> "70"
            else -> return false
        }
        return up.contains(marker)
    }

    private fun runMode08(proc: ServiceProcedure, cmd: String): ServiceResult {
        val raw = sendCommand(cmd, timeoutMs = 3000)
        val up = raw.uppercase()
        val ok = up.contains("48") && !up.contains("NODATA") && !up.contains("ERROR")
        val report = buildString {
            appendLine(if (ok) "Команда принята ($cmd)" else "ЭБУ не подтвердил ($cmd)")
            appendLine("Ответ: ${raw.take(120)}")
            append(warnSuffix(proc))
        }.trim()
        return ServiceResult(ok, proc.title, report, raw)
    }

    /**
     * OEM/UDS best-effort: пробуем несколько команд, собираем ответы.
     * На серийном ELM часто NO DATA — честно пишем в отчёт.
     */
    private fun runOemReset(proc: ServiceProcedure, commands: List<String>): ServiceResult {
        val lines = mutableListOf<String>()
        var anyOk = false
        commands.forEach { cmd ->
            val raw = sendCommand(cmd, timeoutMs = 2000)
            val up = raw.uppercase().replace(" ", "")
            val positive = when {
                cmd.startsWith("14") -> up.contains("54")
                cmd.startsWith("31") -> up.contains("71") || up.contains("7F31")
                cmd.startsWith("2E") -> up.contains("6E") || up.contains("7F2E")
                cmd == "04" -> up.contains("44")
                else -> !up.contains("NODATA") && !up.contains("ERROR") && raw.isNotBlank()
            }
            if (positive && !up.contains("NODATA")) anyOk = true
            lines += "$cmd → ${raw.take(80).ifBlank { "(пусто)" }}"
        }
        val report = buildString {
            appendLine(if (anyOk) "Есть положительный ответ ЭБУ" else "ЭБУ не подтвердил OEM-команды")
            appendLine("(типично для клона ELM / закрытого протокола ВАЗ)")
            appendLine()
            lines.forEach { appendLine(it) }
            append(warnSuffix(proc))
            if (proc.confirmText.isNotBlank()) {
                appendLine()
                appendLine("Дальше вручную:")
                appendLine(proc.confirmText.substringAfter("?\n", "").ifBlank { proc.description })
            }
        }.trim()
        return ServiceResult(anyOk, proc.title, report, lines.joinToString(" | "))
    }

    private fun warnSuffix(proc: ServiceProcedure): String =
        if (proc.warning.isBlank()) "" else "\n\n⚠ ${proc.warning}"

    companion object {
        /** Предел payload для формул расширенных PID: длиннее — это уже чужие кадры. */
        private const val MAX_PAYLOAD_BYTES = 64

        /**
         * Mode 01 PID, которые ЭБУ часто отдают, не выставляя бит в маске 0100–0180:
         * 0142 — напряжение бортсети, 0146 — темп. воздуха, 015C — темп. масла,
         * 015E — расход топлива. Проверяются адресно: единицы запросов вместо полного скана.
         */
        private val UNADVERTISED_PROBE_COMMANDS =
            setOf("0142", "0146", "015C", "015E")

        val PIDS: LinkedHashMap<String, Triple<String, String, (Int, Int) -> Double>> =
            LinkedHashMap<String, Triple<String, String, (Int, Int) -> Double>>().apply {
                VehicleCatalog.ENGINE_PIDS.forEach { pid ->
                    put(pid.command, Triple(pid.name, pid.unit) { a, b ->
                        pid.formula(listOf(a, b)) ?: 0.0
                    })
                }
            }
    }

    /** Чтение PID по определению (Mode 01 / Mode 22 / Mode 21 slice). */
    fun readPid(def: PidDef, timeoutMs: Long = 1200): Double? {
        val hex = sendCommand(def.command, timeoutMs = timeoutMs).replace(" ", "").uppercase()
        return decodePidHex(def, hex)
    }

    /**
     * Пакетное чтение: одна TX на уникальную команду (важно для PSA 21CB8001 —
     * много датчиков из одного кадра). Пауза между командами — PSA-стиль.
     *
     * Строки набора расширенных PID несут собственный ATSH, поэтому команды разбиваются на
     * группы: сначала идут PID под штатным заголовком блока, затем — под своими.
     */
    @Synchronized
    fun readPidsGrouped(
        defs: List<PidDef>,
        timeoutMs: Long = 2000,
        interCmdPauseMs: Long = 0
    ): List<SensorReading> {
        // На OEM-канале PSA команды Mode 01 живут на штатной OBD-адресации:
        // читаем их отдельным проходом и возвращаемся на канал ЭБУ.
        if (psaChannel != null) {
            val (mode01, oem) = defs.partition { it.command.startsWith("01") }
            if (mode01.isNotEmpty()) {
                val out = mutableListOf<SensorReading>()
                if (oem.isNotEmpty()) out += readPidsOnCurrentBus(oem, timeoutMs, interCmdPauseMs)
                out += withObdBus { readPidsOnCurrentBus(mode01, timeoutMs, interCmdPauseMs) }
                return out
            }
        }
        return readPidsOnCurrentBus(defs, timeoutMs, interCmdPauseMs)
    }

    private fun readPidsOnCurrentBus(
        defs: List<PidDef>,
        timeoutMs: Long,
        interCmdPauseMs: Long
    ): List<SensorReading> {
        val plain = linkedMapOf<String, MutableList<PidDef>>()
        val withHeader = linkedMapOf<String, MutableList<PidDef>>()
        defs.forEach { def ->
            val header = def.pidHeader.trim().uppercase()
            if (header.isEmpty()) {
                plain.getOrPut(def.command.uppercase()) { mutableListOf() }.add(def)
            } else {
                withHeader.getOrPut("$header|${def.command.uppercase()}") { mutableListOf() }.add(def)
            }
        }

        val out = mutableListOf<SensorReading>()
        var first = true
        fun tx(cmd: String, group: List<PidDef>) {
            if (!first && interCmdPauseMs > 0) Thread.sleep(interCmdPauseMs)
            first = false
            val hex = sendCommand(cmd, timeoutMs = timeoutMs).replace(" ", "").uppercase()
            group.forEach { def ->
                val v = decodePidHex(def, hex) ?: return@forEach
                out += SensorReading(def, v)
            }
        }

        try {
            if (plain.isNotEmpty()) {
                ensurePidHeader(null)
                plain.forEach { (cmd, group) -> tx(cmd, group) }
            }
            if (withHeader.isNotEmpty()) {
                var current: String? = null
                withHeader.forEach { (key, group) ->
                    val header = key.substringBefore('|')
                    if (header != current) {
                        ensurePidHeader(header)
                        current = header
                    }
                    tx(key.substringAfter('|'), group)
                }
            }
        } finally {
            if (withHeader.isNotEmpty()) ensurePidHeader(null)
        }
        return out
    }

    /**
     * Переключение ATSH под конкретную строку набора расширенных PID.
     * `null` — вернуть штатный заголовок блока/профиля (с ATCRA, если он подтверждён).
     */
    private fun ensurePidHeader(header: String?) {
        val target = header?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
        // На OEM-канале PSA штатный заголовок — сам канал (6A8/8110F1/7DF)
        if (target == null && psaChannel != null) {
            pidHeaderOverride = psaChannel?.header
            return
        }
        if (target == pidHeaderOverride) return
        if (!transport.isConnected) {
            pidHeaderOverride = target
            return
        }
        if (target == null) {
            pidHeaderOverride = null
            selectModule(currentModule)
            activeProfile?.let { applyProfileHeaders(it) }
        } else {
            // ATCRA от профиля/блока отсечёт ответы чужого адреса — снимаем фильтр
            if (pidHeaderOverride == null) sendCommand("ATAR")
            sendCommand("ATSH$target")
            pidHeaderOverride = target
        }
    }

    /**
     * Подготовка шины под PSA OEM: канал из [PsaChannels] (CAN 6A8/665, KWP 8110F1, OBD 7DF).
     * Идемпотентно: повторный вызов на том же канале шлёт только tester present.
     * @return true, если канал выставлен (или уже был выставлен).
     */
    fun preparePsaOemBus(channel: PsaChannel? = null): Boolean {
        if (!transport.isConnected) return false
        val target = channel ?: psaChannel ?: return false
        if (target.isObd) {
            // Штатная адресация: если уходили на OEM-канал — вернуться один раз,
            // в цикле опроса больше ничего не трогаем.
            if (psaChannel != null) restoreObdBusAfterPsa()
            return true
        }
        if (psaChannel?.id != target.id) applyPsaChannel(target) else psaKeepAlive()
        return true
    }

    /**
     * Полная настройка адаптера под OEM-канал PSA:
     * `ATAL → ATH0 → ATS0 → [ATVn] → ATSP → ATSH → ATCRA → ATFC… → [ATFI] → [ATSW00]`.
     * На CAN flow control обязателен: ЭБУ PSA отвечает не с `ID+8`, и без
     * `ATFCSH`+`ATFCSD`+`ATFCSM1` многосегментные ответы не собираются.
     */
    fun applyPsaChannel(channel: PsaChannel): String {
        if (!transport.isConnected) {
            psaChannel = if (channel.isObd) null else channel
            DebugLog.w("PSA канал ${channel.label}: адаптер не подключён")
            return "not connected"
        }
        val prev = psaChannel
        val steps = linkedMapOf<String, String>()
        fun step(cmd: String, timeoutMs: Long = 2500): String {
            val r = sendCommand(cmd, timeoutMs = timeoutMs).replace("\r", " ").trim()
            steps[cmd] = r.ifBlank { "(пусто)" }
            return r
        }
        step("ATE0")
        step("ATL0")
        step("ATS0")
        // ATH0 — индексы OEM считаются от начала кадра (61CB…) без CAN-ID/PCI
        step("ATH0")
        step("ATAL")

        if (channel.isObd) {
            // Штатная адресация: выходим из PSA-режима, канал остаётся только «целью».
            psaChannel = null
            pidHeaderOverride = null
            restoreObdProtocol()
            step("ATFCSM0")
            step("ATAR")
            step("ATSH${channel.header}")
            step("ATDPN", timeoutMs = 800)
            psaKeepAliveAt = System.currentTimeMillis()
            DebugLog.d(
                "PSA канал ${channel.label}: штатная OBD-адресация " +
                    "(ATSH${channel.header}=${steps["ATSH${channel.header}"]})"
            )
            return steps.entries.joinToString(" ") { "${it.key}=${it.value.take(20)}" }
        }

        psaChannel = channel
        pidHeaderOverride = channel.header
        channel.atvMode?.let { v -> step("ATV$v") }
        channel.protocol?.let { proto -> step("ATSP$proto") }
        step("ATAR")
        step("ATSH${channel.header}")
        channel.filter?.let { filter -> step("ATCRA$filter") }
        if (channel.fcHeader != null) {
            step("ATFCSH${channel.fcHeader}")
            step("ATFCSD300000")
            step("ATFCSM1")
        } else {
            step("ATFCSM0")
        }
        if (channel.fastInit) {
            step("ATFI", timeoutMs = 3500)
            Thread.sleep(200)
        }
        if (channel.sendAtsw00) step("ATSW00")
        // ATDPN после ручного ATSP: «6» — протокол задан, «A6» — адаптер всё ещё в авто
        val adapterProto = step("ATDPN", timeoutMs = 800)
        psaKeepAliveAt = System.currentTimeMillis()
        // Короткая пауза перед сессией/identify (reference ~1 с после AT).
        Thread.sleep(200)

        // AT OK ≠ ответ ЭБУ: канал только настроен на адаптере до кадров 61/62.
        DebugLog.i(
            buildString {
                append("PSA канал настроен (AT OK): ").append(channel.label)
                if (prev != null && prev.id != channel.id) append(" ← с ").append(prev.label)
                append("\n  шаги: ").append(
                    steps.entries.joinToString(" ") { "${it.key}=${it.value.take(20)}" }
                )
                append("\n  протокол адаптера: ATDPN=").append(adapterProto.ifBlank { "—" })
            }
        )
        // ATDPN с авто-префиксом («A6») — адаптер так и не зафиксировал протокол.
        val expected = channel.protocol?.toString()
        if (expected != null && !adapterProto.uppercase().endsWith(expected)) {
            DebugLog.w(
                "PSA канал ${channel.label}: ATDPN=$adapterProto не подтверждает ATSP$expected — " +
                    "адаптер мог не переключить протокол"
            )
        }
        // Клон может «съесть» команду молча (ответ OK, но эффекта нет) — проверяем ключевые.
        val critical = buildList {
            add("ATSH${channel.header}")
            channel.filter?.let { add("ATCRA$it") }
            if (channel.fcHeader != null) add("ATFCSM1")
        }
        val unconfirmed = critical.filterNot { cmd ->
            steps[cmd]?.contains("OK", ignoreCase = true) == true
        }
        if (unconfirmed.isNotEmpty()) {
            DebugLog.w(
                "PSA канал ${channel.label}: не подтверждены ${unconfirmed.joinToString(",")} → " +
                    "адаптер может не поддерживать OEM-адресацию (flow control / ATCRA)"
            )
        }
        return steps.entries.joinToString(" ") { "${it.key}=${it.value.take(20)}" }
    }

    /** Вернуть протокол OBD-шины (ATSP) и, если он не был известен, определить заново. */
    private fun restoreObdProtocol() {
        val proto = lockedProtocol
        if (!proto.isNullOrBlank() && proto != "0") {
            sendCommand("ATSP$proto")
        } else {
            sendCommand("ATSP0")
            lockProtocolFromAdapter()
        }
    }

    /**
     * Снимок «железа» для разбора лога: версия адаптера, фактический протокол, питание.
     * Вызывать, когда ЭБУ молчит: видно, тот ли протокол выбран и жива ли шина.
     */
    fun adapterStateLine(): String {
        if (!transport.isConnected) {
            DebugLog.w("адаптер: не подключён")
            return "адаптер: не подключён"
        }
        val id = sendCommand("ATI", timeoutMs = 800).replace("\r", " ").trim().ifBlank { "—" }
        val dpid = sendCommand("ATDPN", timeoutMs = 800).replace("\r", " ").trim().ifBlank { "—" }
        val desc = sendCommand("ATDP", timeoutMs = 800).replace("\r", " ").trim().ifBlank { "—" }
        val volt = sendCommand("ATRV", timeoutMs = 800).replace("\r", " ").trim().ifBlank { "—" }
        val line = "адаптер: $id · ATDPN=$dpid ($desc) · питание=$volt"
        DebugLog.i(line)
        return line
    }

    /** Tester present: без него ЭБУ PSA выходит из сессии через ~3 с. */
    fun psaKeepAlive(force: Boolean = false) {
        val channel = psaChannel ?: return
        val cmd = channel.testerPresent
        if (cmd.isBlank()) return
        if (!transport.isConnected) return
        val now = System.currentTimeMillis()
        if (!force && now - psaKeepAliveAt < PSA_KEEPALIVE_MS) return
        psaKeepAliveAt = now
        val answer = sendCommand(cmd, timeoutMs = 800)
        val up = answer.uppercase()
        val alive = up.isNotBlank() && !up.contains("NODATA") &&
            !up.contains("ERROR") && !up.contains("?")
        if (!alive) {
            keepAliveMisses++
            if (keepAliveMisses == 1 || keepAliveMisses % 10 == 0) {
                DebugLog.w(
                    "PSA keepalive $cmd не подтверждён x$keepAliveMisses: " +
                        answer.take(30).ifBlank { "(пусто)" }
                )
            }
        } else if (keepAliveMisses > 0) {
            DebugLog.i("PSA keepalive восстановлен после $keepAliveMisses промахов")
            keepAliveMisses = 0
        }
    }

    /** Вернуть штатную OBD-адресацию (и протокол) после работы на OEM-канале. */
    fun restoreObdBusAfterPsa() {
        val had = psaChannel != null
        psaChannel = null
        pidHeaderOverride = null
        if (!transport.isConnected) return
        if (had) {
            sendCommand("ATFCSM0")
            restoreObdProtocol()
        }
        selectModule(currentModule)
        activeProfile?.let { applyProfileHeaders(it) }
        if (had) {
            val dpid = sendCommand("ATDPN", timeoutMs = 800).trim()
            DebugLog.d("PSA канал снят: модуль ${currentModule.id}, ATDPN=${dpid.ifBlank { "—" }}")
        }
    }

    /** Временно уйти на штатный OBD-канал (Mode 01) и вернуться на OEM-канал PSA. */
    private fun <T> withObdBus(block: () -> T): T {
        val channel = psaChannel ?: return block()
        restoreObdBusAfterPsa()
        return try {
            block()
        } finally {
            applyPsaChannel(channel)
        }
    }

    private fun decodePidHex(def: PidDef, hexRaw: String): Double? {
        val hex = hexRaw.replace(" ", "").uppercase()
        if (hex.contains("NODATA") || hex.contains("UNABLETOCONNECT") ||
            hex.contains("STOPPED") || hex.contains("ERROR") || hex.contains("?")
        ) return null

        if (def.fromPidSet) return decodeExprPayload(def, hex)

        when (def.decode) {
            PidDef.Decode.MODE21 -> {
                // 21xx → 61xx… / 22xxxx → 62xxxx…; индексы OEM от начала положительного ответа.
                // Маркер ищем в начале кадра (payload / после CAN-id / после PCI), а не где попало.
                val digits = hex.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
                val marker = PsaOemCatalog.positiveMarker(def.command)
                val base = if (marker.isEmpty()) {
                    0
                } else {
                    PsaOemCatalog.payloadStart(digits, marker) ?: return null
                }
                val frame = digits.substring(base)
                if (def.hexEnd <= def.hexStart || def.hexEnd > frame.length) return null
                val slice = frame.substring(def.hexStart, def.hexEnd)
                val raw = slice.toIntOrNull(16) ?: return null
                val bytes = mutableListOf<Int>()
                var i = 0
                while (i + 2 <= slice.length) {
                    bytes += slice.substring(i, i + 2).toIntOrNull(16) ?: break
                    i += 2
                }
                if (bytes.isEmpty()) bytes += raw and 0xFF
                return def.formula(bytes) ?: (raw * def.scale + def.offset)
            }
            else -> {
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
                    PidDef.Decode.MODE21 -> "" // unreachable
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
        }
    }

    /**
     * PID набора расширенных PID: ищем маркер положительного ответа, отдаём всю payload
     * в формулу (A..Z считаются от первого байта данных).
     */
    private fun decodeExprPayload(def: PidDef, hex: String): Double? {
        val digits = hex.filter { it in '0'..'9' || it in 'A'..'F' }
        val marker = responseMarker(def.command) ?: return null
        val idx = digits.indexOf(marker)
        if (idx < 0) return null
        val bytes = ArrayList<Int>()
        var i = idx + marker.length
        while (i + 2 <= digits.length && bytes.size < MAX_PAYLOAD_BYTES) {
            val v = digits.substring(i, i + 2).toIntOrNull(16) ?: break
            bytes += v
            i += 2
        }
        if (bytes.isEmpty()) return null
        return def.formula(bytes)
    }

    /** Маркер положительного ответа: 21→61, 22→62, 01→41, MUT A0→F0. */
    private fun responseMarker(command: String): String? {
        if (command.length < 4) return null
        val mode = command.substring(0, 2).toIntOrNull(16) ?: return null
        val responseMode = if (mode >= 0xA0) mode + 0x50 else mode + 0x40
        if (responseMode > 0xFF) return null
        return "%02X".format(responseMode) + command.substring(2)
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
     * Маска поддерживаемых PID: 0100 → 0120 → 0140 → 0160 → 0180.
     * В broadcast-режиме (7DF) на запрос отвечают несколько ЭБУ, и ответы склеиваются
     * в одну строку — поэтому берём объединение всех масок. Раньше читалась только
     * первая, и если первым отвечал блок с урезанным набором (АКПП, ABS), параметры
     * двигателя из списка «Все датчики» пропадали.
     */
    private fun readSupportedPidMask(): Set<Int> {
        val supportedIds = mutableSetOf<Int>()

        fun maskAt(hex: String, start: Int): List<Int>? {
            if (start + 8 > hex.length) return null
            return (0..3).mapNotNull { i ->
                hex.substring(start + i * 2, start + i * 2 + 2).toIntOrNull(16)
            }.takeIf { it.size == 4 }
        }

        var base = 0x00
        while (base <= 0x80) {
            val hex = sendCommand("01%02X".format(base)).replace(" ", "").uppercase()
            val expect = "41%02X".format(base)
            var idx = hex.indexOf(expect)
            if (idx < 0) break
            var moreBlocks = false
            while (idx >= 0) {
                val bits = maskAt(hex, idx + expect.length) ?: break
                bits.forEachIndexed { byteIdx, value ->
                    for (bit in 0..7) {
                        if ((value and (0x80 shr bit)) != 0) {
                            val pidNum = base + byteIdx * 8 + bit + 1
                            if (pidNum <= 0xFF) supportedIds.add(pidNum)
                        }
                    }
                }
                // Бит продолжения — достаточно от одного блока: у остальных набор может быть уже.
                if (bits[3] and 0x01 != 0) moreBlocks = true
                idx = hex.indexOf(expect, idx + expect.length + 8)
            }
            if (!moreBlocks) break
            base += 0x20
        }
        return supportedIds
    }

    /** Mode 01 PID, на которые часть ЭБУ отвечает, не выставляя бит в маске 0100–0180. */
    private fun unadvertisedProbePids(): List<PidDef> =
        effectivePids().filter { it.command.uppercase() in UNADVERTISED_PROBE_COMMANDS }

    /**
     * Быстрое обнаружение: bitmask 01xx + каталог модуля/профиля.
     * Без per-PID probe — для All Sensors сразу после connect.
     */
    @Synchronized
    fun discoverSupportedPids(): List<PidDef> {
        DebugLog.i("discoverSupportedPids module=${currentModule.id}")
        val candidates = linkedSetOf<PidDef>()

        val supportedIds = readSupportedPidMask()
        if (supportedIds.isNotEmpty()) {
            DebugLog.i("Support bitmask PIDs: ${supportedIds.size} шт.")
        }
        // Bitmask нет (ЭБУ не отвечает на 01 00) — фильтровать Mode 01 нечем, пробуем всё.
        val hasBitmask = supportedIds.isNotEmpty()

        // Часть ЭБУ отдаёт параметр, не заявляя его в маске (классика — 0142 «напряжение
        // бортсети»). Без адресной проверки такие датчики не попадали в список вовсе.
        val answeredWithoutMask = if (!hasBitmask) emptySet() else
            unadvertisedProbePids()
                .filter { def ->
                    def.command.substring(2).toIntOrNull(16) !in supportedIds &&
                        readPid(def, timeoutMs = 800) != null
                }
                .mapNotNull { def ->
                    DebugLog.i("bitmask: ${def.command} не заявлен, но отвечает — добавлен")
                    def.command.substring(2).toIntOrNull(16)
                }
                .toSet()

        effectivePids().forEach { def ->
            // PID набора проверяются отдельно (probePidSet): у них свой ATSH
            if (def.fromPidSet) return@forEach
            // Mode 01: основной признак поддержки — bitmask 01 00/20/40/60/80.
            // Каталог теперь покрывает весь SAE J1979, поэтому без фильтра скан долго
            // ждал бы таймаут по каждому неотвечающему PID.
            if (def.decode == PidDef.Decode.MODE01 && def.command.length == 4) {
                val id = def.command.substring(2).toIntOrNull(16)
                val supported = id != null && (id in supportedIds || id in answeredWithoutMask)
                if (hasBitmask && !supported) {
                    DebugLog.d("discover skip ${def.command} (нет в bitmask)")
                    return@forEach
                }
                candidates.add(def)
                return@forEach
            }
            // identity Mode 22 (F187/F190/…) — на клонах лавина NODATA
            val cmd = def.command.uppercase()
            if (def.decode == PidDef.Decode.MODE22 && cmd.startsWith("22F1")) {
                DebugLog.d("discover skip identity $cmd")
                return@forEach
            }
            if (def.decode == PidDef.Decode.MODE22 && !profileCanFilter) {
                DebugLog.d("discover skip Mode22 $cmd (UDS/CRA не подтверждён)")
                return@forEach
            }
            candidates.add(def)
        }

        val list = candidates.toList()
        DebugLog.i("discoverSupportedPids: ${list.size}")
        return list
    }

    /**
     * Полный скан: discover + probe каждого PID.
     * Возвращает только датчики, которые реально ответили. Всё, что bitmask скрыл
     * (ЭБУ отвечает, но бит не выставлен, или клон врёт в маске), тоже проверяется —
     * это явный перескан, поэтому время на неотвечающие PID здесь допустимо.
     */
    @Synchronized
    fun scanFoundSensors(): List<SensorReading> {
        DebugLog.i("scanFoundSensors module=${currentModule.id}")
        val candidates = discoverSupportedPids()
        val found = probeAll(candidates)
        // Отвечающие, но не заявленные в маске датчики: без этого шага они не попадали
        // в список никогда — «Перескан» брал каталогом только bitmask.
        val probed = candidates.mapTo(HashSet()) { it.key() }
        val rest = effectivePids().filter {
            it.key() !in probed &&
                !it.fromPidSet &&
                (it.decode != PidDef.Decode.MODE22 || profileCanFilter)
        }
        val extra = if (rest.isEmpty()) emptyList() else probeAll(rest, timeoutMs = 600)
        if (extra.isNotEmpty()) {
            DebugLog.w("вне bitmask ответили ${extra.size} датчиков — добавлены в список")
            found += extra
        }
        if (extPids.isNotEmpty()) {
            val setFound = probePidSet(extPids)
            DebugLog.i("PID set ${activePidSet?.id}: ${setFound.size} из ${extPids.size}")
            WorkLog.append(
                "Набор PID «${activePidSet?.title.orEmpty()}»: ответили " +
                    "${setFound.size} из ${extPids.size} PID"
            )
            found += setFound
        }
        DebugLog.i("scanFoundSensors: ${found.size} из ${probed.size + rest.size}")
        return found
    }

    /**
     * Проба набора PID: у каждой строки свой ATSH, поэтому идём группами.
     * Группа обрывается после [maxMisses] подряд NODATA, а весь проход ограничен
     * [budgetMs] — набор «от другого авто» не должен блокировать перескан.
     */
    private fun probePidSet(
        defs: List<PidDef>,
        timeoutMs: Long = 400,
        maxMisses: Int = 8,
        budgetMs: Long = 12_000
    ): List<SensorReading> {
        if (defs.isEmpty()) return emptyList()
        val started = System.currentTimeMillis()
        val found = mutableListOf<SensorReading>()
        fun outOfBudget() = System.currentTimeMillis() - started > budgetMs
        try {
            for ((header, group) in defs.groupBy { it.pidHeader.uppercase() }) {
                if (outOfBudget()) break
                ensurePidHeader(header.ifEmpty { null })
                var misses = 0
                for (def in group) {
                    if (outOfBudget()) break
                    val v = readPid(def, timeoutMs)
                    if (v == null) {
                        if (++misses >= maxMisses) break
                    } else {
                        misses = 0
                        found += SensorReading(def, v)
                    }
                }
            }
        } finally {
            ensurePidHeader(null)
        }
        return found
    }

    /**
     * Подготовка универсального режима: без марки/модели/профиля и расширенных наборов,
     * только стандартный OBD-II на broadcast 7DF.
     */
    @Synchronized
    fun prepareUniversalMode() {
        clearProfile()
        applyPidSet(null)
        val broadcast = VehicleCatalog.moduleById("broadcast")
        selectModule(broadcast)
        DebugLog.i("universal mode: broadcast 7DF, профиль/наборы отключены")
    }

    /**
     * Универсальное обнаружение по стандартному каталогу SAE J1979 (Mode 01):
     * каждая команда реально пробуется на шине, в результат попадают только ответившие
     * датчики. Одна команда может давать несколько датчиков (0101 MIL/счётчик и т.п.).
     *
     * @param full false — заявленные в bitmask 0100..0180 + частые «скрытые» PID;
     *             true — дополнительно проба всего остального каталога
     */
    @Synchronized
    fun discoverUniversalSensors(
        full: Boolean = false,
        probeTimeoutMs: Long = 800,
        onProgress: ((probed: Int, total: Int, found: Int) -> Unit)? = null
    ): List<SensorReading> {
        if (!transport.isConnected) return emptyList()
        restoreObdBusAfterPsa()
        val defs = VehicleCatalog.ENGINE_PIDS.filter {
            it.decode == PidDef.Decode.MODE01 && it.command.length == 4 && !it.fromPidSet
        }
        val byCommand = linkedMapOf<String, MutableList<PidDef>>()
        defs.forEach { def ->
            byCommand.getOrPut(def.command.uppercase()) { mutableListOf() }.add(def)
        }
        if (byCommand.isEmpty()) return emptyList()

        val mask = runCatching { readSupportedPidMask() }.getOrDefault(emptySet())
        val candidates = LinkedHashSet<String>()
        byCommand.keys.forEach { cmd ->
            val id = cmd.substring(2).toIntOrNull(16)
            if (id != null && id in mask) candidates += cmd
        }
        UNADVERTISED_PROBE_COMMANDS.forEach { cmd ->
            if (cmd in byCommand) candidates += cmd
        }
        // Нет bitmask (ЭБУ не отвечает на 0100) — фильтровать нечем, пробуем весь каталог.
        if (full || mask.isEmpty()) candidates += byCommand.keys

        val decodedByCommand = linkedMapOf<String, List<Pair<PidDef, Double>>>()
        var probed = 0
        var hardFailures = 0
        for (cmd in candidates) {
            if (!transport.isConnected) break
            val group = byCommand[cmd].orEmpty()
            val raw = sendCommand(cmd, timeoutMs = probeTimeoutMs)
            val hex = raw.replace(" ", "").uppercase()
            if (hex.isBlank() || hex == "ERROR" || hex.contains("STOPPED") ||
                hex.contains("UNABLETOCONNECT")
            ) {
                hardFailures++
                if (hardFailures >= 3) {
                    DebugLog.w("universal scan: шина не отвечает — прерываем скан")
                    break
                }
            } else {
                hardFailures = 0
            }
            val values = group.mapNotNull { def ->
                decodePidHex(def, hex)?.let { def to it }
            }
            if (values.isNotEmpty()) {
                decodedByCommand[cmd] = values
                values.forEach { (def, v) ->
                    DebugLog.d("UNIVERSAL FOUND ${def.command} ${def.name}=$v ${def.unit}")
                }
            }
            probed++
            onProgress?.invoke(probed, candidates.size, decodedByCommand.size)
        }

        // Порядок результата — как в каталоге, чтобы список датчиков не прыгал между сканами.
        val result = mutableListOf<SensorReading>()
        byCommand.forEach { (cmd, group) ->
            val decoded = decodedByCommand[cmd] ?: return@forEach
            val byKey = decoded.associateBy { it.first.key() }
            group.forEach { def ->
                byKey[def.key()]?.second?.let { result += SensorReading(def, it) }
            }
        }
        DebugLog.i(
            "discoverUniversalSensors: команд=${byCommand.size}, проб=${candidates.size}, " +
                "найдено=${result.size}"
        )
        WorkLog.append(
            "Универсальный скан: найдено ${result.size} датчиков " +
                "(${decodedByCommand.size} команд из ${candidates.size} проверенных)"
        )
        return result
    }

    @Volatile
    private var lastPollRecoverAt = 0L

    /** Восстановление шины после серии пустых циклов опроса (адаптер жив, но шина «ослепла»). */
    @Synchronized
    fun recoverPollingBus(): Boolean {
        if (!transport.isConnected) return false
        val now = System.currentTimeMillis()
        if (now - lastPollRecoverAt < 5000L) return false
        lastPollRecoverAt = now
        DebugLog.w("poll: восстановление шины после пустых циклов")
        return try {
            val channel = psaChannel
            if (channel != null) {
                applyPsaChannel(channel)
            } else {
                sendCommand("ATE0", timeoutMs = 1200)
                sendCommand("ATL0", timeoutMs = 1200)
                sendCommand("ATS0", timeoutMs = 1200)
                sendCommand("ATH0", timeoutMs = 1200)
                sendCommand("ATAL", timeoutMs = 1200)
                restoreObdProtocol()
                selectModule(currentModule)
                activeProfile?.let { applyProfileHeaders(it) }
                if (initCommands.isNotEmpty()) runInitCommands(initCommands)
            }
            true
        } catch (e: Exception) {
            DebugLog.e("recoverPollingBus", e)
            false
        }
    }

    private fun probeAll(defs: List<PidDef>, timeoutMs: Long = 1200): MutableList<SensorReading> {
        val found = mutableListOf<SensorReading>()
        defs.forEach { def ->
            val v = readPid(def, timeoutMs)
            if (v != null) {
                found += SensorReading(def, v)
                DebugLog.d("FOUND ${def.command} ${def.name}=$v ${def.unit}")
            } else {
                DebugLog.d("SKIP ${def.command} ${def.name}")
            }
        }
        return found
    }
}

/** Период tester present на OEM-канале PSA: ЭБУ держит сессию ~3 с. */
private const val PSA_KEEPALIVE_MS = 2500L

/** Ответы ELM327, означающие клин/сбой шины, а не данные. */
private val WEDGE_TOKENS = listOf(
    "BUSINIT", "BUSERROR", "FBERROR", "BUFFERFULL", "DATAERROR",
    "LVRESET", "ACTALERT", "STOPPED", "UNABLETOCONNECT", "CANERROR"
)
