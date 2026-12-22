package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import kotlin.concurrent.thread

class AiActivity : BaseScreenActivity() {

    private lateinit var ai: AiAnalyzer
    private lateinit var store: OnDeviceModelStore
    private lateinit var spinProvider: Spinner
    private lateinit var spinModel: Spinner
    private lateinit var txtSummary: TextView
    private lateinit var txtResult: TextView
    private lateinit var layoutProgress: View
    private lateinit var progressBar: ProgressBar
    private lateinit var txtProgress: TextView
    private lateinit var layoutError: View
    private lateinit var txtError: TextView
    private lateinit var btnRun: Button
    private lateinit var btnQuick: Button
    private lateinit var btnCancel: Button
    private lateinit var chkDtcs: CheckBox
    private lateinit var chkSensors: CheckBox
    private lateinit var chkWorkLog: CheckBox
    private lateinit var chkTrip: CheckBox
    private lateinit var spinWorkLog: Spinner
    private lateinit var spinTrip: Spinner
    private lateinit var btnPrepare: Button
    private lateinit var btnCtxAll: Button
    private lateinit var txtContext: TextView

    private var workLogSessions: List<WorkLog.SessionInfo> = emptyList()
    private var tripSessions: List<TripRecorder.TripInfo> = emptyList()
    @Volatile private var preparing = false
    /** Режим, из которого открыт AI: определяет источник контекста и отдельное хранилище. */
    private var aiMode: AiMode = AiMode.OBD
    private val psaMode: Boolean get() = aiMode == AiMode.PSA

    private var suppressSpinner = false
    @Volatile private var analyzing = false
    @Volatile private var quickBusy = false
    /** Номер текущего запуска; отмена увеличивает его, и результаты старых потоков игнорируются. */
    @Volatile private var runId = 0
    private var progressTicker: Runnable? = null
    private var analyzeStartedAt = 0L
    private val uiHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        aiMode = if (intent?.hasExtra(EXTRA_MODE) == true) {
            AiMode.fromKey(intent?.getStringExtra(EXTRA_MODE))
        } else {
            ObdSession.activeAiMode()
        }
        setupScreen(aiMode.title, R.layout.content_ai)
        ai = AiAnalyzer(this)
        store = ai.onDeviceStore()

        spinProvider = findViewById(R.id.spinAiProvider)
        spinModel = findViewById(R.id.spinAiModel)
        txtSummary = findViewById(R.id.txtAiConfigSummary)
        txtResult = findViewById(R.id.txtAiResult)
        layoutProgress = findViewById(R.id.layoutAiProgress)
        progressBar = findViewById(R.id.progressAi)
        txtProgress = findViewById(R.id.txtAiProgress)
        layoutError = findViewById(R.id.layoutAiError)
        txtError = findViewById(R.id.txtAiError)
        btnRun = findViewById(R.id.btnRunAi)
        btnQuick = findViewById(R.id.btnQuickAi)
        btnCancel = findViewById(R.id.btnCancelAi)
        btnCancel.setOnClickListener { cancelAi() }
        chkDtcs = findViewById(R.id.chkAiDtcs)
        chkSensors = findViewById(R.id.chkAiSensors)
        chkWorkLog = findViewById(R.id.chkAiWorkLog)
        chkTrip = findViewById(R.id.chkAiTrip)
        spinWorkLog = findViewById(R.id.spinAiWorkLogSession)
        spinTrip = findViewById(R.id.spinAiTrip)
        btnPrepare = findViewById(R.id.btnPrepareContext)
        btnCtxAll = findViewById(R.id.btnAiCtxAll)
        txtContext = findViewById(R.id.txtAiContextSummary)

        spinProvider.adapter = SpinnerAdapters.of(this, LlmProviders.available.map { it.title })

        spinProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner) return
                bindModels(LlmProviders.available.getOrElse(pos) { LlmProviders.available.first() }, preferModel = null, persist = true)
                refreshSummary()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        spinModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner || analyzing) return
                persistSelection()
                refreshSummary()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        if (ObdSession.aiReport(aiMode).isNotBlank()) txtResult.text = ObdSession.aiReport(aiMode)

        findViewById<Button>(R.id.btnOpenAiSettings).apply {
            if (!Features.CLOUD_AI) text = "Настройки AI / скачать модель"
            setOnClickListener {
                startActivity(Intent(this@AiActivity, SettingsActivity::class.java))
            }
        }
        btnRun.setOnClickListener { runAi() }
        btnQuick.setOnClickListener { runQuick() }
        findViewById<Button>(R.id.btnCopyAiError).setOnClickListener {
            val text = txtError.text?.toString().orEmpty()
            if (text.isBlank()) toast("Нечего копировать")
            else AppGuide.copyText(this, "ai_error", text)
        }
        btnCtxAll.setOnClickListener {
            chkDtcs.isChecked = true
            chkSensors.isChecked = true
            chkWorkLog.isChecked = true
            chkTrip.isChecked = true
            refreshContextUi()
        }
        val onChk = { _: android.widget.CompoundButton, _: Boolean -> refreshContextUi() }
        chkDtcs.setOnCheckedChangeListener(onChk)
        chkSensors.setOnCheckedChangeListener(onChk)
        chkWorkLog.setOnCheckedChangeListener(onChk)
        chkTrip.setOnCheckedChangeListener(onChk)
        btnPrepare.setOnClickListener { prepareContext() }

        reloadSpinnersFromPrefs()
        reloadWorkLogSessions()
        reloadTripSessions()
        ObdSession.aiPrepared(aiMode)?.let {
            txtContext.text = "Режим: ${aiMode.shortLabel}\n" + it.summary()
        }
        refreshContextUi()
    }

    override fun onResume() {
        super.onResume()
        if (!analyzing) reloadSpinnersFromPrefs()
        reloadWorkLogSessions()
        reloadTripSessions()
        refreshSummary()
        refreshContextUi()
    }

    override fun onDestroy() {
        stopProgressTicker()
        super.onDestroy()
    }

    private fun reloadSpinnersFromPrefs() {
        val cfg = ai.loadRemoteConfig()
        val pIdx = LlmProviders.available.indexOfFirst { it.id == cfg.provider.id }.coerceAtLeast(0)
        suppressSpinner = true
        spinProvider.setSelection(pIdx)
        bindModels(
            LlmProviders.available.getOrElse(pIdx) { LlmProviders.available.first() },
            preferModel = cfg.model,
            persist = false
        )
        suppressSpinner = false
    }

    private fun bindModels(provider: LlmProvider, preferModel: String?, persist: Boolean) {
        val models: List<String> = when (provider.id) {
            "local_only" -> listOf("—")
            "ondevice_llm" -> OnDeviceModelCatalog.MODELS.map { it.id }
            else -> if (provider.models.isEmpty()) listOf("—") else provider.models
        }
        val labels = when (provider.id) {
            "ondevice_llm" -> OnDeviceModelCatalog.MODELS.map { it.spinnerLabel() }
            else -> models
        }
        suppressSpinner = true
        spinModel.adapter = SpinnerAdapters.of(this, labels)
        val prefer = preferModel?.takeIf { it.isNotBlank() && it != "—" }
            ?: if (provider.id == "ondevice_llm") store.selectedId() else null
        val mi = prefer?.let { id -> models.indexOf(id) }?.takeIf { it >= 0 } ?: 0
        spinModel.setSelection(mi.coerceIn(0, (models.size - 1).coerceAtLeast(0)))
        suppressSpinner = false
        spinModel.isEnabled = provider.id != "local_only" && !analyzing
        if (persist) persistSelection()
    }

    private fun selectedProvider(): LlmProvider =
        LlmProviders.available.getOrElse(spinProvider.selectedItemPosition) { LlmProviders.available.first() }

    private fun selectedModelId(): String {
        val provider = selectedProvider()
        return when (provider.id) {
            "local_only" -> ""
            "ondevice_llm" -> OnDeviceModelCatalog.MODELS
                .getOrElse(spinModel.selectedItemPosition) { OnDeviceModelCatalog.MODELS.first() }.id
            else -> {
                val models = provider.models
                models.getOrElse(spinModel.selectedItemPosition) { models.firstOrNull().orEmpty() }
                    .takeIf { it != "—" }.orEmpty()
            }
        }
    }

    private fun persistSelection() {
        val provider = selectedProvider()
        val model = selectedModelId()
        if (provider.id == "ondevice_llm" && model.isNotBlank()) {
            store.setSelectedId(model)
        }
        val prev = ai.loadRemoteConfig()
        ai.saveRemoteConfig(provider.id, model, prev.apiKey, prev.customUrl)
    }

    private fun refreshSummary() {
        val cfg = ai.loadRemoteConfig()
        val provider = selectedProvider()
        val model = selectedModelId().ifBlank { cfg.model }
        txtSummary.text = buildString {
            append("Сейчас: ${provider.title}\n")
            append("Модель: ${model.ifBlank { "—" }}\n")
            when (provider.id) {
                "local_only" -> append("Режим: только правила OBD (быстро, офлайн)")
                "ondevice_llm" -> {
                    val spec = OnDeviceModelCatalog.byId(model.ifBlank { store.selectedId() })
                    append("Статус файла: ${store.statusText(spec)}")
                    if (!store.isDownloaded(spec)) {
                        append("\nНужно скачать модель в Настройках")
                    }
                    if (spec.needsToken && store.hfToken().isBlank() && !store.isDownloaded(spec)) {
                        append("\nHF-токен не задан")
                    }
                }
                else -> append(
                    "Ключ: " + if (cfg.apiKey.isBlank()) "не задан (Настройки)" else "••••${cfg.apiKey.takeLast(4)}"
                )
            }
        }
    }

    private fun setAnalyzingUi(active: Boolean) {
        analyzing = active
        btnRun.isEnabled = !active && !preparing && !quickBusy
        btnQuick.isEnabled = !active && !preparing && !quickBusy
        spinProvider.isEnabled = !active && !preparing
        spinModel.isEnabled = !active && !preparing && selectedProvider().id != "local_only"
        btnRun.text = if (active) "Анализ…" else "Глубокий AI-анализ"
        btnCancel.visibility = if (active) View.VISIBLE else View.GONE
        setContextControlsEnabled(!active && !preparing && !quickBusy)
    }

    /**
     * Быстрый разбор: только правила OBD (без сети и модели). Ответ появляется сразу —
     * это «первый взгляд», глубокий анализ можно запустить следом.
     */
    private fun runQuick() {
        if (analyzing || preparing || quickBusy) {
            toast("Уже выполняется")
            return
        }
        val opts = selectedContextOptions()
        if (!opts.any()) {
            toast("Отметьте хотя бы один источник контекста")
            return
        }
        clearError()
        val workLogSession = selectedWorkLogSession()
        val tripSession = selectedTripSession()
        quickBusy = true
        btnQuick.isEnabled = false
        btnRun.isEnabled = false
        btnQuick.text = "Разбор…"
        showProgress(-1, "Быстрый разбор: правила OBD · ${opts.label()}")

        thread(name = "ai-quick") {
            val started = SystemClock.elapsedRealtime()
            try {
                val pack = AiContextPrep.sliceForAnalysis(
                    options = opts,
                    prepared = ObdSession.aiPrepared(aiMode),
                    workLogSession = workLogSession,
                    tripSession = tripSession,
                    mode = aiMode
                )
                val report = ai.analyzeQuick(pack)
                val ms = SystemClock.elapsedRealtime() - started
                ObdSession.setAiReport(aiMode, report)
                WorkLog.append(
                    "AI быстрый разбор [${aiMode.shortLabel}] · ${opts.label()} · ${ms}мс"
                )
                runOnUiSafe {
                    quickBusy = false
                    btnQuick.text = "Быстрый разбор"
                    btnQuick.isEnabled = true
                    btnRun.isEnabled = true
                    setContextControlsEnabled(true)
                    txtResult.text = report
                    finishProgressOk("Готово · правила OBD · ${ms}мс · ${opts.label()}")
                }
            } catch (t: Throwable) {
                DebugLog.e("ai-quick", t as? Exception ?: Exception(t))
                runOnUiSafe {
                    quickBusy = false
                    btnQuick.text = "Быстрый разбор"
                    btnQuick.isEnabled = true
                    btnRun.isEnabled = true
                    setContextControlsEnabled(true)
                    showError("Быстрый разбор не удался:\n${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
    }

    private fun setContextControlsEnabled(enabled: Boolean) {
        chkDtcs.isEnabled = enabled
        chkSensors.isEnabled = enabled
        chkWorkLog.isEnabled = enabled
        chkTrip.isEnabled = enabled
        spinWorkLog.isEnabled = enabled && chkWorkLog.isChecked
        spinTrip.isEnabled = enabled && chkTrip.isChecked
        btnPrepare.isEnabled = enabled
        btnCtxAll.isEnabled = enabled
    }

    private fun selectedContextOptions(): AiContextPrep.Options = AiContextPrep.Options(
        includeDtcs = chkDtcs.isChecked,
        includeSensors = chkSensors.isChecked,
        includeWorkLog = chkWorkLog.isChecked,
        includeTrip = chkTrip.isChecked
    )

    private fun selectedWorkLogSession(): WorkLog.SessionInfo? =
        workLogSessions.getOrNull(spinWorkLog.selectedItemPosition)

    private fun selectedTripSession(): TripRecorder.TripInfo? =
        tripSessions.getOrNull(spinTrip.selectedItemPosition)

    private fun reloadWorkLogSessions() {
        workLogSessions = WorkLog.listSessions()
        val labels = if (workLogSessions.isEmpty()) {
            listOf("Нет сессий лога")
        } else {
            workLogSessions.map { it.label() }
        }
        val prevId = selectedWorkLogSession()?.id
        spinWorkLog.adapter = SpinnerAdapters.of(this, labels)
        val idx = prevId?.let { id -> workLogSessions.indexOfFirst { it.id == id } }?.takeIf { it >= 0 } ?: 0
        if (labels.isNotEmpty()) spinWorkLog.setSelection(idx.coerceIn(0, labels.lastIndex))
    }

    private fun reloadTripSessions() {
        tripSessions = TripRecorder.listTrips()
        val labels = if (tripSessions.isEmpty()) {
            listOf("Нет поездок CSV")
        } else {
            tripSessions.map { it.label() }
        }
        val prevId = selectedTripSession()?.id
        spinTrip.adapter = SpinnerAdapters.of(this, labels)
        val idx = prevId?.let { id -> tripSessions.indexOfFirst { it.id == id } }?.takeIf { it >= 0 } ?: 0
        if (labels.isNotEmpty()) spinTrip.setSelection(idx.coerceIn(0, labels.lastIndex))
    }

    private fun refreshContextUi() {
        spinWorkLog.isEnabled = !analyzing && !preparing && chkWorkLog.isChecked
        spinTrip.isEnabled = !analyzing && !preparing && chkTrip.isChecked
        val opts = selectedContextOptions()
        val prepared = ObdSession.aiPrepared(aiMode)
        if (prepared != null) {
            txtContext.text = "Режим: ${aiMode.shortLabel}\n" +
                prepared.summary() +
                "\n\nДля анализа сейчас: ${opts.label()}"
        } else {
            txtContext.text = buildString {
                append(
                    when (aiMode) {
                        AiMode.PSA ->
                            "PSA: контекст собирается из OEM-карты ЭБУ, Mode 01 и DTC.\n"
                        AiMode.UNIVERSAL ->
                            "Универсальный режим: контекст собирается из broadcast 7DF, " +
                                "подтверждённых датчиков Mode 01 и DTC.\n"
                        AiMode.OBD ->
                            "OBD-режим: контекст собирается из выбранного блока/профиля, " +
                                "DTC и датчиков.\n"
                    }
                )
                append("Контекст ещё не собран.\n")
                append("Выбрано: ${opts.label()}\n")
                append("Нажмите «Подготовить контекст», чтобы считать отмеченные источники ")
                append("(с адаптера, если подключены, иначе из кэша / лога / поездки).")
            }
        }
    }

    private fun prepareContext() {
        if (analyzing || preparing) {
            toast("Подождите, занято")
            return
        }
        val opts = selectedContextOptions()
        if (!opts.any()) {
            toast("Отметьте хотя бы один источник")
            return
        }
        preparing = true
        setContextControlsEnabled(false)
        btnPrepare.text = "Сбор…"
        btnRun.isEnabled = false
        clearError()
        val session = selectedWorkLogSession()
        val trip = selectedTripSession()
        // Снимок до любых append: пока опрос пишет лог, не перечитываем его и не ждём файл.
        val logBusy = ObdSession.polling
        val frozenLog = if (opts.includeWorkLog) AiContextPrep.loadWorkLog(session) else null
        val frozenTrip = if (opts.includeTrip) AiContextPrep.loadTrip(trip) else null
        val obd = try {
            ObdSession.requireConnected()
        } catch (_: Exception) {
            null
        }
        showProgress(
            10,
            if (logBusy) {
                "Лог/опрос идёт — контекст на момент нажатия (${aiMode.shortLabel}), затем проверка…"
            } else {
                "Подготовка контекста (${aiMode.shortLabel}): ${opts.label()}…"
            }
        )
        thread(name = "ai-ctx") {
            try {
                DebugLog.i(
                    "AI-ctx start mode=${aiMode.key} ${opts.label()} " +
                        "connected=${obd != null} logBusy=$logBusy"
                )
                val pack = AiContextPrep.prepareForMode(
                    mode = aiMode,
                    obd = obd,
                    options = opts,
                    workLogSession = session,
                    tripSession = trip,
                    frozenWorkLog = frozenLog,
                    frozenTrip = frozenTrip,
                    useSessionCache = logBusy
                )
                ObdSession.setAiPrepared(aiMode, pack)
                WorkLog.append("AI-контекст подготовлен [${aiMode.shortLabel}]: ${opts.label()}")
                DebugLog.i(
                    "AI-ctx OK mode=${aiMode.key} sensors=${pack.sensors.size} " +
                        "dtc=${pack.dtcs.size}+${pack.pendingDtcs.size}+${pack.permanentDtcs.size} " +
                        "log=${pack.workLog.length}"
                )
                runOnUiSafe {
                    preparing = false
                    btnPrepare.text = "Подготовить контекст"
                    refreshContextUi()
                    txtResult.text =
                        "Контекст снят и отправлен на проверку (${aiMode.shortLabel}).\n\n" +
                            pack.summary()
                    runAi()
                }
            } catch (t: Throwable) {
                DebugLog.e("ai-ctx", t as? Exception ?: Exception(t))
                runOnUiSafe {
                    preparing = false
                    btnPrepare.text = "Подготовить контекст"
                    setAnalyzingUi(false)
                    showError("Не удалось подготовить контекст:\n${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
    }

    private fun showProgress(stepPct: Int, message: String) {
        layoutProgress.visibility = View.VISIBLE
        layoutError.visibility = View.GONE
        progressBar.isIndeterminate = stepPct < 0
        if (stepPct >= 0) progressBar.progress = stepPct.coerceIn(0, 100)
        txtProgress.text = message
    }

    private fun showError(message: String) {
        stopProgressTicker()
        layoutProgress.visibility = View.GONE
        layoutError.visibility = View.VISIBLE
        AppGuide.setLinkifiedText(txtError, message)
        setAnalyzingUi(false)
    }

    private fun clearError() {
        layoutError.visibility = View.GONE
        txtError.text = ""
    }

    private fun finishProgressOk(message: String) {
        stopProgressTicker()
        layoutProgress.visibility = View.VISIBLE
        progressBar.isIndeterminate = false
        progressBar.progress = 100
        txtProgress.text = message
        setAnalyzingUi(false)
    }

    private fun startProgressTicker(baseMessage: String) {
        stopProgressTicker()
        analyzeStartedAt = SystemClock.elapsedRealtime()
        val tick = object : Runnable {
            override fun run() {
                if (!analyzing) return
                val sec = ((SystemClock.elapsedRealtime() - analyzeStartedAt) / 1000L).toInt()
                val pulse = 35 + ((sec * 7) % 50)
                progressBar.isIndeterminate = false
                progressBar.progress = pulse
                txtProgress.text = "$baseMessage\nПрошло: ${sec}с…"
                uiHandler.postDelayed(this, 1000L)
            }
        }
        progressTicker = tick
        uiHandler.post(tick)
    }

    private fun stopProgressTicker() {
        progressTicker?.let { uiHandler.removeCallbacks(it) }
        progressTicker = null
    }

    /** Отмена текущей проверки: UI сбрасывается сразу, поздний результат отбрасывается. */
    private fun cancelAi() {
        if (!analyzing) return
        val onDevice = ai.loadRemoteConfig().provider.id == "ondevice_llm"
        runId++ // инвалидирует запущенный поток
        ai.cancelRemote() // обрывает HTTP-запрос / перебор моделей
        stopProgressTicker()
        layoutProgress.visibility = View.GONE
        clearError()
        setAnalyzingUi(false)
        val note = if (onDevice) {
            "⛔ Проверка отменена.\nЛокальная модель дорабатывает текущий ответ в фоне " +
                "(нативную генерацию прервать нельзя) — следующий запуск начнётся после неё."
        } else {
            "⛔ Проверка отменена."
        }
        txtResult.text = if (ObdSession.aiReport(aiMode).isNotBlank()) {
            note + "\n\n— Предыдущий отчёт —\n" + ObdSession.aiReport(aiMode)
        } else note
        WorkLog.append("AI анализ отменён пользователем")
        toast("Проверка отменена")
    }

    private fun runAi() {
        if (analyzing || preparing || quickBusy) {
            toast("Уже выполняется")
            return
        }
        val opts = selectedContextOptions()
        if (!opts.any()) {
            toast("Отметьте хотя бы один источник контекста")
            return
        }
        persistSelection()
        clearError()
        setAnalyzingUi(true)
        showProgress(5, "1/3 · Сборка контекста (${opts.label()})…")

        val myRun = ++runId
        fun ui(block: () -> Unit) = runOnUiSafe { if (myRun == runId) block() }
        val workLogSession = selectedWorkLogSession()
        val tripSession = selectedTripSession()

        thread(name = "ai-run") {
            try {
                DebugLog.i(
                    "AI-run start mode=${aiMode.key} opts=${opts.label()} " +
                        "prepared=${ObdSession.aiPrepared(aiMode) != null}"
                )
                DebugLog.persistNow()
                val pack = AiContextPrep.sliceForAnalysis(
                    options = opts,
                    prepared = ObdSession.aiPrepared(aiMode),
                    workLogSession = workLogSession,
                    tripSession = tripSession,
                    mode = aiMode
                )
                DebugLog.i(
                    "AI-run pack dtc=${pack.dtcs.size} sensors=${pack.sensors.size} " +
                        "logChars=${pack.workLog.length} tripChars=${pack.tripSummary.length}"
                )
                DebugLog.persistNow()
                if (myRun != runId) return@thread
                ui {
                    showProgress(15, "1/3 · Локальные правила · ${opts.label()}")
                }
                val local = try {
                    ai.analyzeLocal(pack)
                } catch (e: Exception) {
                    DebugLog.e("ai-local", e)
                    ui {
                        showError("Ошибка локальных правил:\n${e.message}")
                        txtResult.text = "Анализ прерван."
                    }
                    return@thread
                }
                if (myRun != runId) return@thread
                WorkLog.append("AI локальный анализ выполнен [${aiMode.shortLabel}] (${opts.label()})")
                val cfg = ai.loadRemoteConfig()
                DebugLog.i("AI-run provider=${cfg.provider.id} model=${cfg.model}")

                when {
                    cfg.provider.id == "local_only" -> {
                        ObdSession.setAiReport(aiMode, local)
                        ui {
                            txtResult.text = local
                            finishProgressOk(
                                "Готово · только правила OBD · ${opts.label()}\n" +
                                    "Модель не выбрана: для глубокого анализа выберите провайдера " +
                                    "в настройках AI или используйте «Быстрый разбор»."
                            )
                        }
                    }
                    cfg.provider.id == "ondevice_llm" -> {
                        if (!store.isDownloaded()) {
                            val out = local + "\n\n— Локальная нейросеть не скачана."
                            ObdSession.setAiReport(aiMode, out)
                            ui {
                                txtResult.text = out
                                showError(
                                    "Модель не скачана.\n" +
                                        "Настройки → HF-токен → выбрать модель → Скачать."
                                )
                            }
                            return@thread
                        }
                        ui {
                            // не копируем огромный local+log в TextView до ответа — меньше риск OOM
                            txtResult.text = "Локальные правила готовы.\nОжидание ответа нейросети…"
                            showProgress(40, "2/3 · On-device: ${ai.onDeviceEngine().modelLabel()}\nКонтекст ужат для телефона")
                            startProgressTicker("2/3 · Генерация on-device (${ai.onDeviceEngine().modelLabel()})")
                        }
                        DebugLog.i("AI-run on-device begin ${ai.onDeviceEngine().modelLabel()}")
                        DebugLog.persistNow()
                        try {
                            val text = ai.analyzeOnDevice(pack)
                            if (myRun != runId) {
                                WorkLog.append("AI on-device: результат отменённого запуска отброшен")
                                return@thread
                            }
                            val out = local + "\n\n=== On-device: ${ai.onDeviceEngine().modelLabel()} ===\n" + text
                            ObdSession.setAiReport(aiMode, out)
                            WorkLog.append("AI on-device OK")
                            DebugLog.i("AI-run on-device OK")
                            ui {
                                txtResult.text = out
                                finishProgressOk("Готово · on-device ${ai.onDeviceEngine().modelLabel()}")
                            }
                        } catch (t: Throwable) {
                            if (myRun != runId) return@thread
                            DebugLog.e("ondevice-ai", t as? Exception ?: Exception(t))
                            val msg = t.message ?: t.javaClass.simpleName
                            val out = local + "\n\n❌ On-device LLM: $msg"
                            ObdSession.setAiReport(aiMode, out)
                            WorkLog.append("AI on-device ошибка: $msg")
                            ui {
                                txtResult.text = out
                                showError(
                                    "Ошибка локальной нейросети:\n$msg\n\n" +
                                        "При 3 источниках контекст большой — попробуйте без лога, " +
                                        "модель легче (270M / 1B) или облако."
                                )
                            }
                        }
                    }
                    !ai.isRemoteEnabled() -> {
                        val out = local + "\n\n— Облако не настроено (нет API-ключа)."
                        ObdSession.setAiReport(aiMode, out)
                        ui {
                            txtResult.text = out
                            showError(
                                "Для «${cfg.provider.title}» нужен API-ключ.\n" +
                                    "Откройте Настройки и сохраните ключ, либо выберите локальную модель / правила."
                            )
                        }
                    }
                    !VehicleProfiles.cloudConsent(this@AiActivity) -> {
                        val out = local + "\n\n— Нет согласия на облачный AI."
                        ObdSession.setAiReport(aiMode, out)
                        ui {
                            txtResult.text = out
                            showError(getString(R.string.ai_cloud_consent_needed))
                        }
                    }
                    else -> {
                        ui {
                            txtResult.text = "Локальные правила готовы.\nЗапрос в облако…"
                            showProgress(55, "2/3 · Облако: ${cfg.provider.title} / ${cfg.model.ifBlank { "…" }}")
                            startProgressTicker("2/3 · Ожидание ответа ${cfg.provider.title}")
                        }
                        try {
                            val remote = ai.analyzeRemote(pack, isCancelled = { myRun != runId })
                            if (myRun != runId) return@thread
                            val out = local + "\n\n=== ${cfg.provider.title} / ${remote.modelUsed} ===\n" + remote.text
                            ObdSession.setAiReport(aiMode, out)
                            WorkLog.append("AI облако OK: ${remote.modelUsed}")
                            ui {
                                txtResult.text = out
                                finishProgressOk("Готово · ${cfg.provider.title} / ${remote.modelUsed}")
                            }
                        } catch (e: AiAnalyzer.AiCancelledException) {
                            return@thread
                        } catch (e: Exception) {
                            if (myRun != runId) return@thread
                            val out = local + "\n\n❌ Облако: ${e.message}"
                            ObdSession.setAiReport(aiMode, out)
                            WorkLog.append("AI облако ошибка: ${e.message}")
                            DebugLog.e("ai-remote", e)
                            ui {
                                txtResult.text = out
                                showError("Ошибка облачного анализа:\n${e.message}")
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                DebugLog.e("AI-run FATAL", t as? Exception ?: Exception(t))
                DebugLog.persistNow()
                WorkLog.append("AI FATAL: ${t.message}")
                if (myRun != runId) return@thread
                ui {
                    showError(
                        "Сбой AI-анализа (процесс мог бы упасть):\n" +
                            "${t.javaClass.simpleName}: ${t.message}\n\n" +
                            "Попробуйте без «Лог работы» или облачный пресет."
                    )
                    txtResult.text = "Анализ прерван из‑за сбоя."
                }
            } finally {
                DebugLog.persistNow()
            }
        }
    }

    private fun runOnUiSafe(block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                block()
            } catch (t: Throwable) {
                DebugLog.e("ui", t as? Exception ?: Exception(t))
            }
        } else {
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                try {
                    block()
                } catch (t: Throwable) {
                    DebugLog.e("ui", t as? Exception ?: Exception(t))
                }
            }
        }
    }

    companion object {
        /** Режим экрана: OBD / универсальный / PSA — от него зависит контекст и отчёт. */
        const val EXTRA_MODE = "ai_mode"
        const val MODE_OBD = "obd"
        const val MODE_UNIVERSAL = "universal"
        const val MODE_PSA = "psa"
    }
}
