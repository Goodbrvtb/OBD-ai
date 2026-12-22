package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import kotlin.concurrent.thread

class SettingsActivity : BaseScreenActivity() {

    private lateinit var txtFontSize: TextView
    private lateinit var ai: AiAnalyzer
    private lateinit var store: OnDeviceModelStore
    private lateinit var spinProvider: Spinner
    private lateinit var spinModel: Spinner
    private lateinit var spinOnDevice: Spinner
    private lateinit var editKey: EditText
    private lateinit var editUrl: EditText
    private lateinit var txtHint: TextView
    private lateinit var editHfToken: EditText
    private lateinit var txtOnDeviceStatus: TextView
    private lateinit var txtOnDeviceProgress: TextView
    private lateinit var progressOnDevice: ProgressBar
    private lateinit var layoutDownloadError: View
    private lateinit var txtDownloadError: TextView
    private lateinit var spinVehicleProfiles: Spinner
    private lateinit var editVehicleMake: EditText
    private lateinit var editVehicleModel: EditText
    private lateinit var editVehicleDisp: EditText
    private lateinit var editVehicleYear: EditText
    private var vehicleList: List<VehicleProfile> = emptyList()
    private var editingVehicleId: String? = null
    private lateinit var spinPidSet: Spinner
    private lateinit var txtPidSetInfo: TextView
    private lateinit var spinElmInit: Spinner
    private lateinit var editElmInit: EditText
    private lateinit var txtElmInitInfo: TextView
    private val pickPidCsv =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importPidCsv(uri)
        }
    /** Индекс 0 — «Не использовать», дальше выбранные наборы PID. */
    private var pidSetIds: List<PidSet?> = emptyList()
    private var elmInitEntries: List<Pair<String, String>> = emptyList()
    @Volatile private var suppressPidSpinner = false
    @Volatile private var suppressVehicleSpinner = false
    @Volatile private var downloading = false
    private var lastDownloadError: String = ""
    private var lastErrorSpec: OnDeviceModelSpec? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_settings), R.layout.content_settings)

        ai = AiAnalyzer(this)
        store = ai.onDeviceStore()

        val sectionGeneral = findViewById<View>(R.id.sectionGeneral)
        val sectionAi = findViewById<View>(R.id.sectionAi)
        val sectionModel = findViewById<View>(R.id.sectionModel)
        val rgTabs = findViewById<RadioGroup>(R.id.rgSettingsTabs)
        fun selectTab(checkedId: Int) {
            sectionGeneral.visibility = if (checkedId == R.id.tabGeneral) View.VISIBLE else View.GONE
            sectionAi.visibility = if (checkedId == R.id.tabAi) View.VISIBLE else View.GONE
            sectionModel.visibility = if (checkedId == R.id.tabModel) View.VISIBLE else View.GONE
            listOf(R.id.tabGeneral, R.id.tabAi, R.id.tabModel).forEach { id ->
                findViewById<RadioButton>(id).setBackgroundResource(
                    if (id == checkedId) R.color.obd_section_chip_on else R.color.obd_section_chip
                )
            }
        }
        rgTabs.setOnCheckedChangeListener { _, checkedId -> selectTab(checkedId) }
        selectTab(R.id.tabGeneral)

        val chkDebug = findViewById<CheckBox>(R.id.chkDebugEnabled)
        val editMac = findViewById<EditText>(R.id.editSettingsMac)
        txtFontSize = findViewById(R.id.txtFontSize)
        val rgSpeed = findViewById<RadioGroup>(R.id.rgPollSpeed)
        val prefs = AppPrefs.prefs(this)

        spinProvider = findViewById(R.id.spinLlmProvider)
        spinModel = findViewById(R.id.spinLlmModel)
        spinOnDevice = findViewById(R.id.spinOnDeviceModel)
        editKey = findViewById(R.id.editApiKey)
        editUrl = findViewById(R.id.editApiUrl)
        editHfToken = findViewById(R.id.editHfToken)
        txtHint = findViewById(R.id.txtLlmHint)
        txtOnDeviceStatus = findViewById(R.id.txtOnDeviceStatus)
        txtOnDeviceProgress = findViewById(R.id.txtOnDeviceProgress)
        progressOnDevice = findViewById(R.id.progressOnDevice)
        layoutDownloadError = findViewById(R.id.layoutDownloadError)
        txtDownloadError = findViewById(R.id.txtDownloadError)

        findViewById<Button>(R.id.btnCopyDownloadError).setOnClickListener {
            val text = lastDownloadError.ifBlank { txtDownloadError.text?.toString().orEmpty() }
            if (text.isBlank()) {
                toast("Нечего копировать")
            } else {
                AppGuide.copyText(this, "download_error", text)
            }
        }
        findViewById<Button>(R.id.btnOpenModelPage).setOnClickListener {
            val spec = lastErrorSpec ?: currentOnDeviceSpec()
            AppGuide.openUrl(this, spec.licenseUrl)
        }
        findViewById<Button>(R.id.btnOpenHfTokens).setOnClickListener {
            AppGuide.openUrl(this, AppGuide.HF_TOKENS_URL)
        }

        chkDebug.isChecked = prefs.getBoolean(AppPrefs.KEY_DEBUG, true)
        DebugLog.enabled = chkDebug.isChecked
        editMac.setText(prefs.getString(AppPrefs.KEY_LAST_MAC, "") ?: "")
        refreshFontLabel()

        spinVehicleProfiles = findViewById(R.id.spinVehicleProfiles)
        editVehicleMake = findViewById(R.id.editVehicleMake)
        editVehicleModel = findViewById(R.id.editVehicleModel)
        editVehicleDisp = findViewById(R.id.editVehicleDisp)
        editVehicleYear = findViewById(R.id.editVehicleYear)
        setupVehicleProfilesUi()

        setupProtocolSpinner()
        bindPidViews()
        setupElmInitUi()
        setupPidSetUi()
        if (!Features.EXTENDED_PIDS) {
            listOf(R.id.blockElmProtocol, R.id.blockElmInit, R.id.blockPidSet)
                .forEach { findViewById<View>(it).visibility = View.GONE }
        }

        findViewById<CheckBox>(R.id.chkCloudConsent).isChecked = VehicleProfiles.cloudConsent(this)
        findViewById<CheckBox>(R.id.chkSendFullVin).isChecked = VehicleProfiles.sendFullVin(this)

        when (AppPrefs.pollSpeed(this)) {
            AppPrefs.SPEED_TURBO -> findViewById<RadioButton>(R.id.rbSpeedTurbo).isChecked = true
            AppPrefs.SPEED_NORMAL -> findViewById<RadioButton>(R.id.rbSpeedNormal).isChecked = true
            else -> findViewById<RadioButton>(R.id.rbSpeedFast).isChecked = true
        }

        findViewById<TextView>(R.id.txtGuideShort).text = AppGuide.shortGuide()
        findViewById<Button>(R.id.btnShowGuide).setOnClickListener {
            AppGuide.showLocalModelDialog(this, currentOnDeviceSpec().licenseUrl)
        }

        editHfToken.setText(store.hfToken())
        findViewById<Button>(R.id.btnSaveHfToken).setOnClickListener {
            store.setHfToken(editHfToken.text.toString())
            toast(if (store.hfToken().isBlank()) "Токен очищен" else "HF-токен сохранён")
            refreshOnDeviceStatus()
        }

        spinProvider.adapter = SpinnerAdapters.of(this, LlmProviders.available.map { it.title })

        spinOnDevice.adapter = SpinnerAdapters.of(
            this,
            OnDeviceModelCatalog.MODELS.map { it.spinnerLabel() }
        )

        val selIdx = OnDeviceModelCatalog.MODELS.indexOfFirst { it.id == store.selectedId() }
            .coerceAtLeast(0)
        spinOnDevice.setSelection(selIdx)
        spinOnDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                store.setSelectedId(OnDeviceModelCatalog.MODELS[pos].id)
                refreshOnDeviceStatus()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        val cfg = ai.loadRemoteConfig()
        val idx = LlmProviders.available.indexOfFirst { it.id == cfg.provider.id }.coerceAtLeast(0)
        spinProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                bindProvider(LlmProviders.available.getOrElse(pos) { LlmProviders.available.first() }, null)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        spinProvider.setSelection(idx)
        bindProvider(LlmProviders.available.getOrElse(idx) { LlmProviders.available.first() }, cfg.model)
        editKey.setText(cfg.apiKey)
        editUrl.setText(cfg.customUrl.ifBlank { LlmProviders.available.getOrElse(idx) { LlmProviders.available.first() }.baseUrl })
        if (!Features.CLOUD_AI) {
            listOf(R.id.editApiKey, R.id.editApiUrl, R.id.chkCloudConsent, R.id.chkSendFullVin)
                .forEach { findViewById<View>(it).visibility = View.GONE }
        }

        if (!prefsHadManualPick()) {
            val rec = DeviceAiHints.advice(this).recommendedId
            val recIdx = OnDeviceModelCatalog.MODELS.indexOfFirst { it.id == rec }
            if (recIdx >= 0) {
                spinOnDevice.setSelection(recIdx)
                store.setSelectedId(rec)
            }
        }
        refreshOnDeviceStatus()

        findViewById<Button>(R.id.btnFontMinus).setOnClickListener {
            AppPrefs.bumpFont(this, -AppPrefs.FONT_STEP)
            refreshFontLabel()
        }
        findViewById<Button>(R.id.btnFontPlus).setOnClickListener {
            AppPrefs.bumpFont(this, AppPrefs.FONT_STEP)
            refreshFontLabel()
        }

        rgSpeed.setOnCheckedChangeListener { _, checkedId ->
            val speed = when (checkedId) {
                R.id.rbSpeedTurbo -> AppPrefs.SPEED_TURBO
                R.id.rbSpeedNormal -> AppPrefs.SPEED_NORMAL
                else -> AppPrefs.SPEED_FAST
            }
            AppPrefs.setPollSpeed(this, speed)
        }

        findViewById<Button>(R.id.btnDownloadModel).setOnClickListener { downloadModel() }
        findViewById<Button>(R.id.btnCancelDownload).setOnClickListener {
            store.cancelDownload()
            toast("Отмена…")
        }
        findViewById<Button>(R.id.btnDeleteModel).setOnClickListener {
            val spec = currentOnDeviceSpec()
            ai.onDeviceEngine().closeAll()
            store.delete(spec)
            refreshOnDeviceStatus()
            toast("Модель удалена")
        }

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            DebugLog.enabled = chkDebug.isChecked
            val speed = when (rgSpeed.checkedRadioButtonId) {
                R.id.rbSpeedTurbo -> AppPrefs.SPEED_TURBO
                R.id.rbSpeedNormal -> AppPrefs.SPEED_NORMAL
                else -> AppPrefs.SPEED_FAST
            }
            AppPrefs.setPollSpeed(this, speed)
            prefs.edit()
                .putBoolean(AppPrefs.KEY_DEBUG, chkDebug.isChecked)
                .putString(AppPrefs.KEY_LAST_MAC, editMac.text.toString().trim().uppercase())
                .apply()
            ElmInitCatalog.setCustomText(this, editElmInit.text.toString())
            refreshElmInitInfo()
            // текущий редактируемый профиль авто тоже сохраняем
            saveCurrentVehicleForm(makeActive = false, toastOk = false)
            VehicleProfiles.setCloudConsent(
                this,
                findViewById<CheckBox>(R.id.chkCloudConsent).isChecked
            )
            VehicleProfiles.setSendFullVin(
                this,
                findViewById<CheckBox>(R.id.chkSendFullVin).isChecked
            )
            saveAi()
            toast("Настройки сохранены")
        }
        findViewById<Button>(R.id.btnClearCaches).setOnClickListener {
            DebugLog.clear()
            WorkLog.clearCurrentOnly()
            toast("Текущий лог очищен (история сессий сохранена)")
        }
    }

    override fun onDestroy() {
        store.cancelDownload()
        super.onDestroy()
    }

    private fun prefsHadManualPick(): Boolean =
        store.isDownloaded() ||
            getSharedPreferences(AiAnalyzer.PREFS, MODE_PRIVATE)
                .getString(AiAnalyzer.KEY_PROVIDER, "") == "ondevice_llm"

    private fun currentOnDeviceSpec(): OnDeviceModelSpec =
        OnDeviceModelCatalog.MODELS.getOrElse(spinOnDevice.selectedItemPosition) {
            OnDeviceModelCatalog.MODELS.first()
        }

    private fun refreshOnDeviceStatus() {
        val spec = currentOnDeviceSpec()
        val advice = DeviceAiHints.advice(this)
        val tokenOk = store.hfToken().isNotBlank()
        txtOnDeviceStatus.text = buildString {
            append(advice.headline)
            append("\n")
            append(advice.detail)
            append("\n\nHF-токен: ")
            append(
                when {
                    tokenOk -> "задан (••••${store.hfToken().takeLast(4)})"
                    !spec.needsToken -> "не нужен для этой модели"
                    else -> "НЕТ — скачивание не сработает (401)"
                }
            )
            if (spec.isGguf) append("\nФормат: GGUF (llama.cpp, только arm64, CPU)")
            if (spec.hasGithubSource()) {
                append("\nИсточник: GitHub Releases ${spec.githubRepo} (${spec.githubAssets.size} част.)")
            }
            append("\nЛицензия модели: ${spec.licenseUrl}")
            append("\n\nВыбрано: ${spec.title} (${spec.sizeLabel()})")
            append("\n")
            append(spec.description)
            append(
                "\nМин. RAM: ~${spec.minRamGb} ГБ · backend: " +
                    if (spec.isGguf) "CPU (llama.cpp)" else if (spec.preferGpu) "GPU→CPU" else "CPU→GPU"
            )
            append("\nСтатус: ${store.statusText(spec)}")
        }
    }

    private fun downloadModel() {
        if (downloading) {
            toast("Уже скачивается")
            return
        }
        store.setHfToken(editHfToken.text.toString())
        if (store.hfToken().isBlank() && currentOnDeviceSpec().needsToken) {
            val spec = currentOnDeviceSpec()
            val body = AppGuide.downloadErrorText(
                "Нужен HF-токен (hf_...). Без него Hugging Face отвечает 401.",
                spec
            )
            showDownloadError(body, spec)
            toast("Нужен HF-токен")
            AppGuide.showLocalModelDialog(this, spec.licenseUrl)
            return
        }
        val spec = currentOnDeviceSpec()
        if (store.isDownloaded(spec)) {
            toast("Уже скачана")
            refreshOnDeviceStatus()
            return
        }
        hideDownloadError()
        downloading = true
        progressOnDevice.visibility = View.VISIBLE
        txtOnDeviceProgress.visibility = View.VISIBLE
        progressOnDevice.progress = 0
        txtOnDeviceProgress.text = "Подключение к серверу…"
        WorkLog.append("Скачивание on-device модели: ${spec.id}")
        thread(name = "model-dl") {
            try {
                store.download(spec) { pct, done, total ->
                    runOnUiSafe {
                        progressOnDevice.progress = pct
                        val mb = done / (1024.0 * 1024.0)
                        val tot = total / (1024.0 * 1024.0)
                        txtOnDeviceProgress.text = "Скачивание $pct% · %.0f / %.0f МБ".format(mb, tot)
                    }
                }
                runOnUiSafe {
                    downloading = false
                    progressOnDevice.visibility = View.GONE
                    hideDownloadError()
                    txtOnDeviceProgress.visibility = View.VISIBLE
                    txtOnDeviceProgress.text = "Готово: ${spec.fileName}"
                    refreshOnDeviceStatus()
                    val pIdx = LlmProviders.available.indexOfFirst { it.id == "ondevice_llm" }
                    if (pIdx >= 0) {
                        spinProvider.setSelection(pIdx)
                        bindProvider(LlmProviders.available[pIdx], spec.id)
                    }
                    saveAi()
                    toast("Модель готова")
                    WorkLog.append("On-device модель скачана: ${spec.fileName}")
                }
            } catch (t: Throwable) {
                DebugLog.e("model-dl", t as? Exception ?: Exception(t))
                WorkLog.append("Ошибка скачивания модели: ${t.message}")
                val body = AppGuide.downloadErrorText(t.message ?: t.javaClass.simpleName, spec)
                runOnUiSafe {
                    downloading = false
                    progressOnDevice.visibility = View.GONE
                    txtOnDeviceProgress.visibility = View.VISIBLE
                    txtOnDeviceProgress.text = "Ошибка скачивания — см. блок ниже"
                    refreshOnDeviceStatus()
                    showDownloadError(body, spec)
                    AppGuide.showDownloadErrorDialog(this@SettingsActivity, body, spec)
                    toast("Ошибка скачивания")
                }
            }
        }
    }

    private fun showDownloadError(body: String, spec: OnDeviceModelSpec) {
        lastDownloadError = body
        lastErrorSpec = spec
        layoutDownloadError.visibility = View.VISIBLE
        AppGuide.setLinkifiedText(txtDownloadError, body)
    }

    private fun hideDownloadError() {
        lastDownloadError = ""
        lastErrorSpec = null
        layoutDownloadError.visibility = View.GONE
        txtDownloadError.text = ""
    }

    private fun bindProvider(provider: LlmProvider, prefer: String?) {
        txtHint.text = provider.hint
        editUrl.visibility = if (provider.id == "custom") View.VISIBLE else View.GONE
        if (provider.id != "custom" && provider.baseUrl.isNotBlank()) editUrl.setText(provider.baseUrl)

        val models: List<String> = when (provider.id) {
            "local_only" -> listOf("—")
            "ondevice_llm" -> OnDeviceModelCatalog.MODELS.map { it.id }
            else -> if (provider.models.isEmpty()) listOf("—") else provider.models
        }

        spinModel.adapter = SpinnerAdapters.of(this, models)
        val mi = prefer?.let { models.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        spinModel.setSelection(mi.coerceIn(0, (models.size - 1).coerceAtLeast(0)))

        val needsKey = provider.id != "local_only" && provider.id != "ondevice_llm"
        editKey.isEnabled = needsKey
        spinModel.isEnabled = provider.id != "local_only"
        editKey.hint = if (needsKey) "API ключ" else "ключ не нужен"
    }

    private fun saveAi() {
        val provider = LlmProviders.available.getOrElse(spinProvider.selectedItemPosition) {
            LlmProviders.available.first()
        }
        val model = spinModel.selectedItem?.toString().orEmpty().takeIf { it != "—" }.orEmpty()
        if (provider.id == "ondevice_llm" && model.isNotBlank()) {
            store.setSelectedId(model)
            val idx = OnDeviceModelCatalog.MODELS.indexOfFirst { it.id == model }
            if (idx >= 0) spinOnDevice.setSelection(idx)
        }
        store.setHfToken(editHfToken.text.toString())
        ai.saveRemoteConfig(provider.id, model, editKey.text.toString(), editUrl.text.toString())
        refreshOnDeviceStatus()
    }

    private fun setupVehicleProfilesUi() {
        findViewById<Button>(R.id.btnVehicleNew).setOnClickListener {
            editingVehicleId = null
            clearVehicleForm()
            toast("Новый профиль — заполните и нажмите «Сохранить»")
        }
        findViewById<Button>(R.id.btnVehicleSave).setOnClickListener {
            saveCurrentVehicleForm(makeActive = true, toastOk = true)
        }
        findViewById<Button>(R.id.btnVehicleDelete).setOnClickListener {
            val id = editingVehicleId
            if (id.isNullOrBlank()) {
                clearVehicleForm()
                toast(getString(R.string.toast_vehicle_deleted))
                return@setOnClickListener
            }
            ObdDialogs.appCompatBuilder(this)
                .setTitle(R.string.btn_vehicle_delete)
                .setMessage(readVehicleForm().label())
                .setPositiveButton(R.string.btn_vehicle_delete) { _, _ ->
                    VehicleProfiles.delete(this, id)
                    editingVehicleId = null
                    reloadVehicleSpinner(selectActive = true)
                    toast(getString(R.string.toast_vehicle_deleted))
                }
                .setNegativeButton(R.string.dtc_clear_cancel, null)
                .create()
                .also { ObdDialogs.ensureReadable(it) }
                .show()
        }
        spinVehicleProfiles.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressVehicleSpinner) return
                if (vehicleList.isEmpty() || pos !in vehicleList.indices) return
                bindVehicleForm(vehicleList[pos])
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        reloadVehicleSpinner(selectActive = true)
    }

    private fun reloadVehicleSpinner(selectActive: Boolean) {
        vehicleList = VehicleProfiles.all(this)
        val labels = if (vehicleList.isEmpty()) {
            listOf(getString(R.string.home_vehicle_none))
        } else {
            vehicleList.map { it.label() }
        }
        suppressVehicleSpinner = true
        spinVehicleProfiles.adapter = SpinnerAdapters.of(this, labels)
        if (vehicleList.isNotEmpty()) {
            val wantId = if (selectActive) VehicleProfiles.activeId(this) else editingVehicleId
            val idx = vehicleList.indexOfFirst { it.id == wantId }.takeIf { it >= 0 } ?: 0
            spinVehicleProfiles.setSelection(idx)
            bindVehicleForm(vehicleList[idx])
        } else {
            editingVehicleId = null
            clearVehicleForm()
        }
        suppressVehicleSpinner = false
    }

    private fun bindVehicleForm(p: VehicleProfile) {
        editingVehicleId = p.id
        editVehicleMake.setText(p.make)
        editVehicleModel.setText(p.model)
        editVehicleDisp.setText(p.displacementL)
        editVehicleYear.setText(p.year)
        when (p.fuelType) {
            VehicleProfile.FUEL_PETROL -> findViewById<RadioButton>(R.id.rbFuelPetrol).isChecked = true
            VehicleProfile.FUEL_DIESEL -> findViewById<RadioButton>(R.id.rbFuelDiesel).isChecked = true
            else -> findViewById<RadioButton>(R.id.rbFuelUnknown).isChecked = true
        }
    }

    private fun clearVehicleForm() {
        editVehicleMake.setText("")
        editVehicleModel.setText("")
        editVehicleDisp.setText("")
        editVehicleYear.setText("")
        findViewById<RadioButton>(R.id.rbFuelUnknown).isChecked = true
    }

    private fun readVehicleFuelType(): String = when (findViewById<RadioGroup>(R.id.rgVehicleFuel).checkedRadioButtonId) {
        R.id.rbFuelPetrol -> VehicleProfile.FUEL_PETROL
        R.id.rbFuelDiesel -> VehicleProfile.FUEL_DIESEL
        else -> VehicleProfile.FUEL_UNKNOWN
    }

    private fun readVehicleForm(): VehicleProfile = VehicleProfile(
        id = editingVehicleId ?: java.util.UUID.randomUUID().toString(),
        make = editVehicleMake.text.toString(),
        model = editVehicleModel.text.toString(),
        displacementL = editVehicleDisp.text.toString(),
        year = editVehicleYear.text.toString(),
        fuelType = readVehicleFuelType()
    )

    private fun saveCurrentVehicleForm(makeActive: Boolean, toastOk: Boolean) {
        val profile = readVehicleForm()
        if (profile.isEmpty()) {
            if (toastOk) toast(getString(R.string.toast_vehicle_empty))
            return
        }
        VehicleProfiles.upsert(this, profile, makeActive = makeActive)
        editingVehicleId = profile.id
        reloadVehicleSpinner(selectActive = makeActive)
        if (toastOk) toast(getString(R.string.toast_vehicle_saved))
    }

    private fun refreshFontLabel() {
        txtFontSize.text = "${AppPrefs.fontSp(this).toInt()} sp"
    }

    /** Выбор протокола ELM327 (ATSP<n>); применяется при следующем подключении. */
    private fun setupProtocolSpinner() {
        val spinner = findViewById<Spinner>(R.id.spinElmProtocol)
        val protocols = ProtocolCatalog.all(this)
        spinner.adapter = SpinnerAdapters.of(this, protocols.map { it.label })
        val saved = AppPrefs.elmProtocolId(this)
        spinner.setSelection(protocols.indexOfFirst { it.id == saved }.coerceAtLeast(0))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                AppPrefs.setElmProtocolId(this@SettingsActivity, protocols[pos].id)
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    /** Все view блока PID/инициализации привязываются до первого refresh (иначе lateinit). */
    private fun bindPidViews() {
        spinPidSet = findViewById(R.id.spinPidSet)
        txtPidSetInfo = findViewById(R.id.txtPidSetInfo)
        spinElmInit = findViewById(R.id.spinElmInit)
        editElmInit = findViewById(R.id.editElmInit)
        txtElmInitInfo = findViewById(R.id.txtElmInitInfo)
    }

    /** Строка инициализации: из набора PID, пресет из справочника или своя. */
    private fun setupElmInitUi() {
        editElmInit.setText(ElmInitCatalog.customText(this))
        rebuildElmInitSpinner()

        spinElmInit.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val entry = elmInitEntries.getOrNull(pos) ?: return
                ElmInitCatalog.setSelectedId(this@SettingsActivity, entry.first)
                editElmInit.visibility =
                    if (entry.first == ElmInitCatalog.CUSTOM) View.VISIBLE else View.GONE
                refreshElmInitInfo()
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun rebuildElmInitSpinner() {
        val presets = ElmInitCatalog.presets(this)
        elmInitEntries = buildList {
            add(ElmInitCatalog.AUTO to getString(R.string.elm_init_auto))
            add(ElmInitCatalog.CUSTOM to getString(R.string.elm_init_custom))
            presets.forEach { preset ->
                val label = if (preset.protocol.isBlank()) preset.title
                else "${preset.title} · ${preset.protocol}"
                add(preset.id to label)
            }
        }
        spinElmInit.adapter = SpinnerAdapters.of(this, elmInitEntries.map { it.second })
        val saved = ElmInitCatalog.selectedId(this)
        val idx = elmInitEntries.indexOfFirst { it.first == saved }.takeIf { it >= 0 } ?: 0
        spinElmInit.setSelection(idx, false)
        editElmInit.visibility =
            if (elmInitEntries[idx].first == ElmInitCatalog.CUSTOM) View.VISIBLE else View.GONE
        refreshElmInitInfo()
    }

    private fun refreshElmInitInfo() {
        val set = pidSetIds.getOrNull(spinPidSet.selectedItemPosition)
        txtElmInitInfo.text = ElmInitCatalog.describe(this, set?.initString)
    }

    /** Набор расширенных PID: выбор, импорт CSV, удаление. */
    private fun setupPidSetUi() {
        findViewById<Button>(R.id.btnImportPidCsv).setOnClickListener {
            runCatching { pickPidCsv.launch(arrayOf("*/*")) }
                .onFailure { toast("Нет файлового менеджера") }
        }
        findViewById<Button>(R.id.btnDeletePidSet).setOnClickListener { deletePidSet() }
        spinPidSet.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressPidSpinner) return
                val set = pidSetIds.getOrNull(pos) ?: return
                PidSets.setSelected(this@SettingsActivity, set?.id)
                ObdSession.manager?.applyPidSet(set)
                refreshPidSetInfo()
                refreshElmInitInfo()
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        reloadPidSpinner()
    }

    private fun reloadPidSpinner() {
        pidSetIds = listOf<PidSet?>(null) + PidSets.all(this)
        val labels = pidSetIds.map { set ->
            if (set == null) getString(R.string.pid_set_none)
            else buildString {
                append(set.title)
                if (set.imported) append(" ").append(getString(R.string.pid_set_imported_suffix))
                append(" · ").append(set.pids.size).append(" PID")
            }
        }
        suppressPidSpinner = true
        spinPidSet.adapter = SpinnerAdapters.of(this, labels)
        val saved = PidSets.selectedId(this)
        val idx = pidSetIds.indexOfFirst { it?.id == saved }.takeIf { it >= 0 } ?: 0
        spinPidSet.setSelection(idx, false)
        suppressPidSpinner = false
        refreshPidSetInfo()
        refreshElmInitInfo()
    }

    private fun refreshPidSetInfo() {
        val set = pidSetIds.getOrNull(spinPidSet.selectedItemPosition)
        txtPidSetInfo.text = if (set == null) {
            "Набор не выбран — используются только штатные PID приложения."
        } else {
            val desc = set.description.take(400)
            "PID: ${set.pids.size}. $desc"
        }
    }

    private fun deletePidSet() {
        val set = pidSetIds.getOrNull(spinPidSet.selectedItemPosition) ?: run {
            toast("Набор не выбран")
            return
        }
        if (!set.imported) {
            toast("Встроенный набор удалить нельзя — выберите «Не использовать»")
            return
        }
        PidSets.delete(this, set.id)
        reloadPidSpinner()
        toast("Набор удалён")
    }

    private fun importPidCsv(uri: android.net.Uri) {
        val name = uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "pids.csv" }
        toast("Чтение $name…")
        thread(name = "pid-import") {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("файл недоступен")
                val result = PidSets.importCsv(this, name, bytes)
                runOnUiSafe {
                    if (result.ok) {
                        reloadPidSpinner()
                        toast("Импортировано ${result.imported} PID, пропущено ${result.skipped}")
                        WorkLog.append(
                            "Импорт CSV «$name»: ${result.imported} PID " +
                                "(пропущено ${result.skipped})"
                        )
                    } else {
                        toast("Импорт не удался: ${result.error}")
                    }
                }
            } catch (e: Exception) {
                DebugLog.e("pid import", e)
                runOnUiSafe { toast("Импорт не удался: ${e.message}") }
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
            Handler(Looper.getMainLooper()).post {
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
