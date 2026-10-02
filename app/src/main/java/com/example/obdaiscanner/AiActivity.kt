package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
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
    private lateinit var btnCancel: Button

    private var suppressSpinner = false
    @Volatile private var analyzing = false
    /** Номер текущего запуска; отмена увеличивает его, и результаты старых потоков игнорируются. */
    @Volatile private var runId = 0
    private var progressTicker: Runnable? = null
    private var analyzeStartedAt = 0L
    private val uiHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen("AI / диагностика", R.layout.content_ai)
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
        btnCancel = findViewById(R.id.btnCancelAi)
        btnCancel.setOnClickListener { cancelAi() }

        ArrayAdapter(this, android.R.layout.simple_spinner_item, LlmProviders.ALL.map { it.title })
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            .also { spinProvider.adapter = it }

        spinProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner) return
                bindModels(LlmProviders.ALL[pos], preferModel = null, persist = true)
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

        if (ObdSession.lastAiReport.isNotBlank()) txtResult.text = ObdSession.lastAiReport

        findViewById<Button>(R.id.btnOpenAiSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        btnRun.setOnClickListener { runAi() }
        findViewById<Button>(R.id.btnCopyAiError).setOnClickListener {
            val text = txtError.text?.toString().orEmpty()
            if (text.isBlank()) toast("Нечего копировать")
            else AppGuide.copyText(this, "ai_error", text)
        }

        reloadSpinnersFromPrefs()
    }

    override fun onResume() {
        super.onResume()
        if (!analyzing) reloadSpinnersFromPrefs()
        refreshSummary()
    }

    override fun onDestroy() {
        stopProgressTicker()
        super.onDestroy()
    }

    private fun reloadSpinnersFromPrefs() {
        val cfg = ai.loadRemoteConfig()
        val pIdx = LlmProviders.ALL.indexOfFirst { it.id == cfg.provider.id }.coerceAtLeast(0)
        suppressSpinner = true
        spinProvider.setSelection(pIdx)
        bindModels(LlmProviders.ALL[pIdx], preferModel = cfg.model, persist = false)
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
        ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            .also { spinModel.adapter = it }
        val prefer = preferModel?.takeIf { it.isNotBlank() && it != "—" }
            ?: if (provider.id == "ondevice_llm") store.selectedId() else null
        val mi = prefer?.let { id -> models.indexOf(id) }?.takeIf { it >= 0 } ?: 0
        spinModel.setSelection(mi.coerceIn(0, (models.size - 1).coerceAtLeast(0)))
        suppressSpinner = false
        spinModel.isEnabled = provider.id != "local_only" && !analyzing
        if (persist) persistSelection()
    }

    private fun selectedProvider(): LlmProvider =
        LlmProviders.ALL.getOrElse(spinProvider.selectedItemPosition) { LlmProviders.ALL.first() }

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
        btnRun.isEnabled = !active
        spinProvider.isEnabled = !active
        spinModel.isEnabled = !active && selectedProvider().id != "local_only"
        btnRun.text = if (active) "Анализ…" else "Запустить AI-анализ"
        btnCancel.visibility = if (active) View.VISIBLE else View.GONE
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
        txtResult.text = if (ObdSession.lastAiReport.isNotBlank()) {
            note + "\n\n— Предыдущий отчёт —\n" + ObdSession.lastAiReport
        } else note
        WorkLog.append("AI анализ отменён пользователем")
        toast("Проверка отменена")
    }

    private fun runAi() {
        if (analyzing) {
            toast("Уже выполняется")
            return
        }
        persistSelection()
        clearError()
        setAnalyzingUi(true)
        showProgress(5, "1/3 · Локальные правила OBD…")

        val myRun = ++runId
        // UI-обновления от отменённого запуска игнорируются
        fun ui(block: () -> Unit) = runOnUiSafe { if (myRun == runId) block() }

        thread(name = "ai-run") {
            val local = try {
                ai.analyzeLocal(ObdSession.lastDtcs, ObdSession.sensorData)
            } catch (e: Exception) {
                DebugLog.e("ai-local", e)
                ui {
                    showError("Ошибка локальных правил:\n${e.message}")
                    txtResult.text = "Анализ прерван."
                }
                return@thread
            }
            if (myRun != runId) return@thread
            WorkLog.append("AI локальный анализ выполнен")
            val cfg = ai.loadRemoteConfig()

            when {
                cfg.provider.id == "local_only" -> {
                    ObdSession.lastAiReport = local
                    ui {
                        txtResult.text = local
                        finishProgressOk("Готово · только правила OBD")
                    }
                }
                cfg.provider.id == "ondevice_llm" -> {
                    if (!store.isDownloaded()) {
                        val out = local + "\n\n— Локальная нейросеть не скачана."
                        ObdSession.lastAiReport = out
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
                        txtResult.text = local + "\n\nОжидание ответа нейросети…"
                        showProgress(40, "2/3 · On-device: ${ai.onDeviceEngine().modelLabel()}\nМожет занять 1–5 мин")
                        startProgressTicker("2/3 · Генерация on-device (${ai.onDeviceEngine().modelLabel()})")
                    }
                    try {
                        val text = ai.analyzeOnDevice(ObdSession.lastDtcs, ObdSession.sensorData)
                        if (myRun != runId) {
                            WorkLog.append("AI on-device: результат отменённого запуска отброшен")
                            return@thread
                        }
                        val out = local + "\n\n=== On-device: ${ai.onDeviceEngine().modelLabel()} ===\n" + text
                        ObdSession.lastAiReport = out
                        WorkLog.append("AI on-device OK")
                        ui {
                            txtResult.text = out
                            finishProgressOk("Готово · on-device ${ai.onDeviceEngine().modelLabel()}")
                        }
                    } catch (t: Throwable) {
                        if (myRun != runId) return@thread
                        DebugLog.e("ondevice-ai", t as? Exception ?: Exception(t))
                        val msg = t.message ?: t.javaClass.simpleName
                        val out = local + "\n\n❌ On-device LLM: $msg"
                        ObdSession.lastAiReport = out
                        WorkLog.append("AI on-device ошибка: $msg")
                        ui {
                            txtResult.text = out
                            showError(
                                "Ошибка локальной нейросети:\n$msg\n\n" +
                                    "Попробуйте модель легче (270M / 1B INT4) или облако в списке выше."
                            )
                        }
                    }
                }
                !ai.isRemoteEnabled() -> {
                    val out = local + "\n\n— Облако не настроено (нет API-ключа)."
                    ObdSession.lastAiReport = out
                    ui {
                        txtResult.text = out
                        showError(
                            "Для «${cfg.provider.title}» нужен API-ключ.\n" +
                                "Откройте Настройки и сохраните ключ, либо выберите локальную модель / правила."
                        )
                    }
                }
                else -> {
                    ui {
                        txtResult.text = local + "\n\nЗапрос в облако…"
                        showProgress(55, "2/3 · Облако: ${cfg.provider.title} / ${cfg.model.ifBlank { "…" }}")
                        startProgressTicker("2/3 · Ожидание ответа ${cfg.provider.title}")
                    }
                    try {
                        val remote = ai.analyzeRemote(
                            ObdSession.lastDtcs,
                            ObdSession.sensorData,
                            isCancelled = { myRun != runId }
                        )
                        if (myRun != runId) return@thread
                        val out = local + "\n\n=== ${cfg.provider.title} / ${remote.modelUsed} ===\n" + remote.text
                        ObdSession.lastAiReport = out
                        WorkLog.append("AI облако OK: ${remote.modelUsed}")
                        ui {
                            txtResult.text = out
                            finishProgressOk("Готово · ${cfg.provider.title} / ${remote.modelUsed}")
                        }
                    } catch (e: AiAnalyzer.AiCancelledException) {
                        return@thread // UI уже сброшен в cancelAi()
                    } catch (e: Exception) {
                        if (myRun != runId) return@thread
                        val out = local + "\n\n❌ Облако: ${e.message}"
                        ObdSession.lastAiReport = out
                        WorkLog.append("AI облако ошибка: ${e.message}")
                        ui {
                            txtResult.text = out
                            showError("Ошибка облачного анализа:\n${e.message}")
                        }
                    }
                }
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
}
