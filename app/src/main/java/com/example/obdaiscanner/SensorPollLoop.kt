package com.example.obdaiscanner

/**
 * Общий цикл опроса датчиков (PSA-стиль): уникальные команды, пауза между TX,
 * keepalive, soft-reconnect. NODATA по PID ≠ обрыв связи.
 * Используется SensorsActivity (универсальный OBD) и PsaActivity.
 */
object SensorPollLoop {

    data class Options(
        val owner: PollOwner,
        val timeoutMs: Long,
        val pauseMs: Long,
        val keepaliveEveryCycles: Int = 25,
        val emptyCyclesWarn: Int = 3,
        /** Раз в сколько циклов писать в лог сводку «ответило X из Y PID». */
        val summaryEveryCycles: Int = 20,
        val prepare: (() -> Unit)? = null,
        val logTag: String = "poll",
        val isAlive: () -> Boolean,
        /** PID на цикл (fast/slow и т.п.). */
        val defsForCycle: (cycle: Int) -> List<PidDef>,
        /** После стольких подряд пустых ответов PID временно исключать из опроса (0 — выкл). */
        val adaptiveSkipAfter: Int = 0,
        /** Раз в сколько циклов повторно пробовать отложенные PID. */
        val adaptiveRetryEvery: Int = 10,
        /** Вызывается, когда вся шина даёт пустые циклы при живом адаптере. */
        val onBusStall: (() -> Unit)? = null
    ) {
        constructor(
            owner: PollOwner,
            defs: List<PidDef>,
            timeoutMs: Long,
            pauseMs: Long,
            keepaliveEveryCycles: Int = 25,
            emptyCyclesWarn: Int = 3,
            summaryEveryCycles: Int = 20,
            prepare: (() -> Unit)? = null,
            logTag: String = "poll",
            isAlive: () -> Boolean,
            adaptiveSkipAfter: Int = 0,
            adaptiveRetryEvery: Int = 10,
            onBusStall: (() -> Unit)? = null
        ) : this(
            owner = owner,
            timeoutMs = timeoutMs,
            pauseMs = pauseMs,
            keepaliveEveryCycles = keepaliveEveryCycles,
            emptyCyclesWarn = emptyCyclesWarn,
            summaryEveryCycles = summaryEveryCycles,
            prepare = prepare,
            logTag = logTag,
            isAlive = isAlive,
            defsForCycle = { defs },
            adaptiveSkipAfter = adaptiveSkipAfter,
            adaptiveRetryEvery = adaptiveRetryEvery,
            onBusStall = onBusStall
        )
    }

    sealed class Event {
        data class Batch(
            val readings: List<ObdManager.SensorReading>,
            val cycle: Int,
            val attempted: List<PidDef> = emptyList()
        ) : Event()

        data class LinkLost(val reason: String) : Event()
    }

    /**
     * Блокирующий цикл — вызывать из фонового потока.
     * Завершается при !isAlive, LinkLost или остановке владельца опроса.
     */
    fun run(obd: ObdManager, opts: Options, onEvent: (Event) -> Unit) {
        try {
            opts.prepare?.invoke()
        } catch (e: Exception) {
            DebugLog.e("${opts.logTag} prepare", e)
        }

        var cycle = 0
        var failStreak = 0
        var reconnectTried = false
        val adaptive = AdaptiveSensorFilter(opts.adaptiveSkipAfter, opts.adaptiveRetryEvery)

        while (opts.isAlive() && ObdSession.elmConnected && ObdSession.isPolling(opts.owner)) {
            try {
                if (!obd.isConnected) {
                    if (!reconnectTried && obd.trySoftReconnect()) {
                        reconnectTried = true
                        failStreak = 0
                        WorkLog.append("${opts.logTag}: soft-reconnect OK")
                        try {
                            opts.prepare?.invoke()
                        } catch (_: Exception) {
                        }
                        continue
                    }
                    WorkLog.append(
                        "${opts.logTag} link-lost: isConnected=false failStreak=$failStreak owner=${opts.owner}"
                    )
                    onEvent(Event.LinkLost("Связь потеряна во время опроса"))
                    return
                }

                if (opts.keepaliveEveryCycles > 0 &&
                    cycle > 0 &&
                    cycle % opts.keepaliveEveryCycles == 0
                ) {
                    try {
                        obd.sendCommand("AT", timeoutMs = 600)
                    } catch (_: Exception) {
                    }
                }

                val requested = opts.defsForCycle(cycle)
                if (requested.isEmpty()) {
                    Thread.sleep(opts.pauseMs.coerceAtLeast(50))
                    cycle++
                    continue
                }
                val defs = adaptive.filter(requested, cycle)
                if (defs.isEmpty()) {
                    Thread.sleep(opts.pauseMs.coerceAtLeast(50))
                    cycle++
                    continue
                }
                val batch = obd.readPidsGrouped(
                    defs,
                    timeoutMs = opts.timeoutMs,
                    interCmdPauseMs = opts.pauseMs
                )
                adaptive.onBatch(defs, batch)
                onEvent(Event.Batch(batch, cycle, defs))
                var answered = batch.size

                if (batch.isNotEmpty()) {
                    failStreak = 0
                } else {
                    failStreak++
                    if (failStreak >= opts.emptyCyclesWarn && !obd.isConnected) {
                        if (!reconnectTried && obd.trySoftReconnect()) {
                            reconnectTried = true
                            failStreak = 0
                            WorkLog.append("${opts.logTag}: soft-reconnect после пустых циклов")
                            try {
                                opts.prepare?.invoke()
                            } catch (_: Exception) {
                            }
                        } else {
                            WorkLog.append(
                                "${opts.logTag} link-lost: пустые циклы isConnected=${obd.isConnected} " +
                                    "failStreak=$failStreak owner=${opts.owner}"
                            )
                            onEvent(Event.LinkLost("Адаптер не отвечает"))
                            return
                        }
                    } else if (failStreak >= opts.emptyCyclesWarn && obd.isConnected) {
                        DebugLog.w(
                            "${opts.logTag}: ${failStreak} пустых циклов, BT жив — переинициализация шины"
                        )
                        try {
                            opts.onBusStall?.invoke()
                        } catch (e: Exception) {
                            DebugLog.e("${opts.logTag} bus-stall", e)
                        }
                        failStreak = 0
                    }
                }

                // Раз в N циклов — одна строка «сколько ответило»: по ней в логе видно,
                // работает опрос или молчит, не разбирая TX/RX каждого PID.
                if (opts.summaryEveryCycles > 0 && cycle > 0 &&
                    cycle % opts.summaryEveryCycles == 0
                ) {
                    DebugLog.d(
                        "${opts.logTag}: цикл $cycle — $answered/${defs.size} PID, " +
                            "пусто подряд: $failStreak"
                    )
                }

                cycle++
                if (opts.pauseMs > 0) Thread.sleep(opts.pauseMs)
            } catch (e: Exception) {
                DebugLog.e(opts.logTag, e)
                WorkLog.append("${opts.logTag} ошибка: ${e.message}")
                failStreak++
                if (failStreak >= opts.emptyCyclesWarn) {
                    if (!obd.isConnected && !reconnectTried && obd.trySoftReconnect()) {
                        reconnectTried = true
                        failStreak = 0
                        WorkLog.append("${opts.logTag}: soft-reconnect после ошибки")
                        try {
                            opts.prepare?.invoke()
                        } catch (_: Exception) {
                        }
                    } else if (!obd.isConnected) {
                        onEvent(Event.LinkLost("Ошибка опроса: ${e.message}"))
                        return
                    } else {
                        DebugLog.w("${opts.logTag}: ошибки при живом BT — переинициализация шины")
                        try {
                            opts.onBusStall?.invoke()
                        } catch (_: Exception) {
                        }
                        failStreak = 0
                    }
                }
                Thread.sleep(200)
            }
        }
    }
}

/**
 * Адаптивный фильтр для опроса: датчик, который перестал отвечать, временно
 * исключается из цикла (не тратит таймаут каждый круг), но периодически
 * пробуется снова — при восстановлении связи возвращается автоматически.
 */
internal class AdaptiveSensorFilter(
    private val skipAfter: Int,
    private val retryEvery: Int
) {
    private val misses = HashMap<String, Int>()

    fun filter(defs: List<PidDef>, cycle: Int): List<PidDef> {
        if (skipAfter <= 0) return defs
        val retry = retryEvery > 0 && cycle > 0 && cycle % retryEvery == 0
        return defs.filter { def ->
            val miss = misses[def.key()] ?: 0
            miss < skipAfter || retry
        }
    }

    fun onBatch(attempted: List<PidDef>, readings: List<ObdManager.SensorReading>) {
        if (skipAfter <= 0) return
        val answeredCommands = readings.mapTo(HashSet()) { it.def.command.uppercase() }
        attempted.forEach { def ->
            val key = def.key()
            if (def.command.uppercase() in answeredCommands) {
                misses.remove(key)
            } else {
                misses[key] = (misses[key] ?: 0) + 1
            }
        }
    }

    fun missCount(def: PidDef): Int = misses[def.key()] ?: 0
}
