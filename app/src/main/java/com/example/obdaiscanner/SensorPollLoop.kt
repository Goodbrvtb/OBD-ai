package com.example.obdaiscanner

/**
 * Общий цикл опроса датчиков (FAP-стиль): уникальные команды, пауза между TX,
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
        val prepare: (() -> Unit)? = null,
        val logTag: String = "poll",
        val isAlive: () -> Boolean,
        /** PID на цикл (fast/slow и т.п.). */
        val defsForCycle: (cycle: Int) -> List<PidDef>
    ) {
        constructor(
            owner: PollOwner,
            defs: List<PidDef>,
            timeoutMs: Long,
            pauseMs: Long,
            keepaliveEveryCycles: Int = 25,
            emptyCyclesWarn: Int = 3,
            prepare: (() -> Unit)? = null,
            logTag: String = "poll",
            isAlive: () -> Boolean
        ) : this(
            owner = owner,
            timeoutMs = timeoutMs,
            pauseMs = pauseMs,
            keepaliveEveryCycles = keepaliveEveryCycles,
            emptyCyclesWarn = emptyCyclesWarn,
            prepare = prepare,
            logTag = logTag,
            isAlive = isAlive,
            defsForCycle = { defs }
        )
    }

    sealed class Event {
        data class Batch(val readings: List<ObdManager.SensorReading>, val cycle: Int) : Event()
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

                val defs = opts.defsForCycle(cycle)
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
                onEvent(Event.Batch(batch, cycle))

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
                            "${opts.logTag}: ${failStreak} пустых циклов, BT жив — продолжаем"
                        )
                        failStreak = 0
                    }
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
                        DebugLog.w("${opts.logTag}: ошибки при живом BT — продолжаем")
                        failStreak = 0
                    }
                }
                Thread.sleep(200)
            }
        }
    }
}
