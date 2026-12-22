package com.example.obdaiscanner

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.obdaiscanner.transport.BleTransport
import com.example.obdaiscanner.transport.BtClassicTransport
import com.example.obdaiscanner.transport.DemoTransport
import com.example.obdaiscanner.transport.ObdTransport
import com.example.obdaiscanner.transport.WifiTransport
import kotlin.concurrent.thread

class ConnectActivity : BaseScreenActivity() {

    companion object {
        const val EXTRA_DEMO = "demo"
        const val EXTRA_UNIVERSAL = "universal"
        private const val REQ_PERMS = 1
        private const val REQ_ENABLE_BT = 2
        private const val CONN_BT = 0
        private const val CONN_BLE = 1
        private const val CONN_WIFI = 2
        private const val CONN_DEMO = 3
        private const val PREFS = "obd_prefs"
        private const val KEY_LAST_MAC = "last_mac"
        private val MAC_REGEX = Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$")
    }

    private lateinit var obd: ObdManager
    private lateinit var spinConnType: Spinner
    private lateinit var layoutBt: View
    private lateinit var layoutWifi: View
    private lateinit var spinDevice: Spinner
    private lateinit var editMac: EditText
    private lateinit var editHost: EditText
    private lateinit var editPort: EditText
    private lateinit var spinBrand: Spinner
    private lateinit var txtBrandInfo: TextView
    private lateinit var spinModel: Spinner
    private lateinit var rowModel: View
    private lateinit var txtModelInfo: TextView
    private lateinit var spinEngine: Spinner
    private lateinit var rowEngine: View
    private lateinit var txtEngineInfo: TextView
    private lateinit var spinModule: Spinner
    private lateinit var txtModuleInfo: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtLog: TextView
    private lateinit var btnOpenPsa: Button
    private var bondedList: List<BluetoothDevice> = emptyList()
    private var universalMode = false
    private var brands: List<BrandGroup> = emptyList()
    private var brandModules: List<EcuModule> = emptyList()
    private var models: List<CarModel> = emptyList()
    private var engines: List<EngineOption> = emptyList()

    /** Подсказка о определённом типе топлива — показывается под списком моторов. */
    private var fuelNote: String = ""
    @Volatile private var suppressBrand = false
    @Volatile private var suppressModule = false
    @Volatile private var suppressModel = false
    @Volatile private var suppressEngine = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen("Подключение", R.layout.content_connect)
        obd = ObdSession.ensureManager()

        spinConnType = findViewById(R.id.spinConnType)
        layoutBt = findViewById(R.id.layoutBt)
        layoutWifi = findViewById(R.id.layoutWifi)
        spinDevice = findViewById(R.id.spinDevice)
        editMac = findViewById(R.id.editMac)
        editHost = findViewById(R.id.editHost)
        editPort = findViewById(R.id.editPort)
        spinBrand = findViewById(R.id.spinBrand)
        txtBrandInfo = findViewById(R.id.txtBrandInfo)
        spinModel = findViewById(R.id.spinModel)
        rowModel = findViewById(R.id.rowModel)
        txtModelInfo = findViewById(R.id.txtModelInfo)
        spinEngine = findViewById(R.id.spinEngine)
        rowEngine = findViewById(R.id.rowEngine)
        txtEngineInfo = findViewById(R.id.txtEngineInfo)
        spinModule = findViewById(R.id.spinModule)
        txtModuleInfo = findViewById(R.id.txtModuleInfo)
        txtStatus = findViewById(R.id.txtStatus)
        txtLog = findViewById(R.id.txtConnectLog)
        btnOpenPsa = findViewById(R.id.btnOpenPsa)
        btnOpenPsa.setOnClickListener {
            startActivity(Intent(this, PsaConnectActivity::class.java))
        }

        WorkLog.init(this)
        getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_LAST_MAC, null)?.let {
            if (it.isNotBlank()) editMac.setText(it)
        }

        spinConnType.adapter = SpinnerAdapters.of(
            this,
            listOf("Bluetooth Classic", "Bluetooth LE", "Wi-Fi", "Демо")
        )

        spinConnType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                layoutWifi.visibility = if (pos == CONN_WIFI) View.VISIBLE else View.GONE
                layoutBt.visibility = if (pos == CONN_WIFI || pos == CONN_DEMO) View.GONE else View.VISIBLE
                if (pos == CONN_BT || pos == CONN_BLE) refreshBonded()
                refreshPsaButton()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        universalMode = !Features.VEHICLE_LEVELS || intent.getBooleanExtra(EXTRA_UNIVERSAL, false)
        setupBrandAndModules()
        setupBrandSearch()
        if (universalMode) applyUniversalPreset()

        spinDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos in bondedList.indices) editMac.setText(bondedList[pos].address)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnRefreshDevices).setOnClickListener { refreshBonded() }
        findViewById<Button>(R.id.btnConnect).setOnClickListener { connect() }
        findViewById<Button>(R.id.btnDetectEcu).setOnClickListener { detectEcu() }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            ObdSession.disconnect()
            txtStatus.text = "Не подключено"
            txtLog.text = "Отключено"
            refreshPsaButton()
        }

        requestPerms()
        if (intent.getBooleanExtra(EXTRA_DEMO, false)) {
            spinConnType.setSelection(CONN_DEMO)
            Handler(Looper.getMainLooper()).postDelayed({ connect() }, 250)
        }
        refreshStatusUi()
    }

    /** Универсальный режим: марка «Универсальный», broadcast 7DF, без выбора модели/блока. */
    private fun applyUniversalPreset() {
        val idx = brands.indexOfFirst { it.id == "generic" }.takeIf { it >= 0 } ?: 0
        suppressBrand = true
        spinBrand.setSelection(idx)
        suppressBrand = false
        val generic = brands.getOrNull(idx) ?: return
        bindModules(generic, preferModuleId = BrandCatalog.DEFAULT_MODULE_ID)
        findViewById<View>(R.id.rowBrand)?.visibility = View.GONE
        findViewById<View>(R.id.rowModule)?.visibility = View.GONE
        rowModel.visibility = View.GONE
        rowEngine.visibility = View.GONE
        findViewById<View>(R.id.btnDetectEcu)?.visibility = View.GONE
        txtStatus.text = "Универсальный режим · AUTO протокол · broadcast 7DF"
    }

    private fun setupBrandAndModules() {
        brands = BrandCatalog.sortedForUi(this)
        suppressBrand = true
        spinBrand.adapter = SpinnerAdapters.of(this, brands.map { it.title })
        val lastId = BrandCatalog.lastBrandId(this)
        val brandIdx = brands.indexOfFirst { it.id == lastId }.takeIf { it >= 0 } ?: 0
        spinBrand.setSelection(brandIdx)
        suppressBrand = false

        spinBrand.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressBrand || pos !in brands.indices) return
                val brand = brands[pos]
                BrandCatalog.setLastBrandId(this@ConnectActivity, brand.id)
                if (ObdSession.elmConnected) ObdSession.brandId = brand.id
                txtBrandInfo.text = brand.description
                bindModules(brand, preferModuleId = brandModules.getOrNull(spinModule.selectedItemPosition)?.id)
                bindModels(brand)
                refreshPsaButton()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        spinModule.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressModule || pos !in brandModules.indices) return
                val m = brandModules[pos]
                txtModuleInfo.text = "${m.description} · ATSH ${m.requestHeader}"
                if (ObdSession.elmConnected) {
                    thread {
                        try {
                            obd.selectModule(m)
                            ObdSession.markConnected(
                                ObdSession.connLabel,
                                m.title,
                                moduleIdValue = m.id,
                                brandIdValue = selectedBrand()?.id
                            )
                            try {
                                ObdSession.sensorsDiscovering = true
                                val pids = obd.discoverSupportedPids()
                                ObdSession.applySupportedPids(pids)
                                WorkLog.append("Датчики (bitmask): ${pids.size} · ${m.title}")
                            } catch (e: Exception) {
                                DebugLog.w("discover after module: ${e.message}")
                            } finally {
                                ObdSession.sensorsDiscovering = false
                            }
                            runOnUi { txtStatus.text = "✅ ${m.title}" }
                        } catch (e: Exception) {
                            runOnUi { txtLog.text = "Ошибка смены блока: ${e.message}" }
                        }
                    }
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        spinModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressModel || pos !in models.indices) return
                bindEngines(models[pos])
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        spinEngine.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressEngine || pos !in engines.indices) return
                txtEngineInfo.text = engineInfoText(engines[pos])
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        bindModules(brands[brandIdx])
        bindModels(brands[brandIdx])
    }

    /** Второй уровень: модели марки. Нет моделей — уровень скрыт, сразу выбор блока. */
    private fun bindModels(brand: BrandGroup) {
        fuelNote = ""
        models = BrandCatalog.modelChoices(brand)
        rowModel.visibility = if (models.isEmpty()) View.GONE else View.VISIBLE
        if (models.isEmpty()) {
            engines = emptyList()
            rowEngine.visibility = View.GONE
            txtModelInfo.text = ""
            txtEngineInfo.text = ""
            return
        }
        suppressModel = true
        spinModel.adapter = SpinnerAdapters.of(this, models.map { it.title })
        spinModel.setSelection(0)
        suppressModel = false
        bindEngines(models[0])
    }

    /** Третий уровень: моторы модели. Нет моторов — уровень скрыт, работает «Авто». */
    private fun bindEngines(model: CarModel) {
        engines = BrandCatalog.engineChoices(model)
        rowEngine.visibility = if (engines.isEmpty()) View.GONE else View.VISIBLE
        txtModelInfo.text =
            if (!model.isAuto && model.platform.isNotBlank()) "Платформа: ${model.platform}" else ""
        if (engines.isEmpty()) {
            txtEngineInfo.text = ""
            return
        }
        suppressEngine = true
        spinEngine.adapter = SpinnerAdapters.of(this, engines.map { it.title })
        spinEngine.setSelection(0)
        suppressEngine = false
        txtEngineInfo.text = engineInfoText(engines[0])
    }

    private fun engineInfoText(engine: EngineOption): String {
        val base = if (engine.isAuto) {
            getString(R.string.engine_auto_hint)
        } else {
            listOfNotNull(
                engine.note.takeIf { it.isNotBlank() },
                getString(R.string.engine_verify_hint)
            ).joinToString(" ")
        }
        return listOfNotNull(fuelNote.takeIf { it.isNotBlank() }, base).joinToString(" ")
    }

    /**
     * Подстановка мотора по типу топлива (Mode 01 PID 0x51). Если подходит ровно один мотор,
     * выбираем его; если несколько — только подсказываем, выбор остаётся за пользователем.
     */
    private fun applyFuelSuggestion(fuel: String?) {
        if (fuel.isNullOrBlank()) {
            fuelNote = ""
            refreshEngineInfo()
            return
        }
        val label = if (fuel == "diesel") "дизель" else "бензин"
        val model = models.getOrNull(spinModel.selectedItemPosition)
        if (engines.size <= 1 || model == null || model.isAuto) {
            fuelNote = ""
            refreshEngineInfo()
            return
        }
        val suggested = BrandCatalog.suggestEngine(model, fuel)
        fuelNote = when {
            suggested != null -> "Определено: $label — выбран «${suggested.title}»."
            else -> "Определено: $label."
        }
        val idx = suggested?.let { s -> engines.indexOfFirst { it.id == s.id } } ?: -1
        if (idx >= 0) {
            spinEngine.setSelection(idx)
        } else {
            refreshEngineInfo()
        }
    }

    private fun refreshEngineInfo() {
        val engine = selectedEngine()
        txtEngineInfo.text = if (engine != null) engineInfoText(engine) else ""
    }

    private fun selectedEngine(): EngineOption? = engines.getOrNull(spinEngine.selectedItemPosition)

    /** Поиск по длинному списку марок: выбор в диалоге сразу переключает спиннер. */
    private fun setupBrandSearch() {
        findViewById<Button>(R.id.btnSearchBrand).setOnClickListener {
            SpinnerSearch.show(
                context = this,
                title = getString(R.string.search_brand),
                items = brands,
                label = { it.title },
                searchText = { BrandCatalog.searchText(it) }
            ) { position ->
                spinBrand.setSelection(position)
            }
        }
    }

    private fun bindModules(brand: BrandGroup, preferModuleId: String? = null) {
        brandModules = brand.modules.ifEmpty { VehicleCatalog.MODULES }
        txtBrandInfo.text = brand.description
        suppressModule = true
        spinModule.adapter = SpinnerAdapters.of(this, brandModules.map { it.title })
        val idx = preferModuleId?.let { id ->
            brandModules.indexOfFirst { it.id == id }.takeIf { it >= 0 }
        } ?: brandModules.indexOfFirst { it.id == BrandCatalog.DEFAULT_MODULE_ID }.takeIf { it >= 0 }
            ?: 0
        spinModule.setSelection(idx)
        suppressModule = false
        val m = brandModules[idx]
        txtModuleInfo.text = "${m.description} · ATSH ${m.requestHeader}"
    }

    private fun selectedModule(): EcuModule =
        brandModules.getOrElse(spinModule.selectedItemPosition) { VehicleCatalog.MODULES.first() }

    private fun selectedBrand(): BrandGroup? =
        brands.getOrNull(spinBrand.selectedItemPosition)

    private fun refreshStatusUi() {
        if (ObdSession.elmConnected) {
            txtStatus.text = "✅ ${ObdSession.ecuLabel}"
        }
        refreshPsaButton()
    }

    /** Кнопка PSA режим — отдельный экран, без смешивания с универсальным OBD. */
    private fun refreshPsaButton() {
        val btLike = spinConnType.selectedItemPosition in listOf(CONN_BT, CONN_BLE, CONN_DEMO)
        btnOpenPsa.visibility = if (btLike) View.VISIBLE else View.GONE
    }

    private fun hasPerms(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPerms() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                perms += Manifest.permission.BLUETOOTH_CONNECT
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                perms += Manifest.permission.BLUETOOTH_SCAN
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (perms.isNotEmpty()) ActivityCompat.requestPermissions(this, perms.toTypedArray(), REQ_PERMS)
        else refreshBonded()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) refreshBonded()
    }

    @SuppressLint("MissingPermission")
    private fun refreshBonded() {
        if (!hasPerms()) {
            spinDevice.adapter = SpinnerAdapters.of(this, listOf("Нет разрешений"))
            bondedList = emptyList()
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) {
            spinDevice.adapter = SpinnerAdapters.of(this, listOf("Bluetooth выключен"))
            bondedList = emptyList()
            return
        }
        bondedList = adapter.bondedDevices.sortedBy { it.name ?: it.address }
        val labels = if (bondedList.isEmpty()) listOf("Нет сопряжённых устройств")
        else bondedList.map { "${it.name ?: "?"}  ${it.address}" }
        spinDevice.adapter = SpinnerAdapters.of(this, labels)
        val prefer = editMac.text.toString().trim()
        val idx = bondedList.indexOfFirst { it.address.equals(prefer, true) }
        if (idx >= 0) spinDevice.setSelection(idx)
        else if (bondedList.isNotEmpty()) editMac.setText(bondedList[0].address)
    }

    @SuppressLint("MissingPermission")
    private fun connect() {
        val type = spinConnType.selectedItemPosition
        if (type != CONN_WIFI && type != CONN_DEMO && !hasPerms()) {
            txtLog.text = "Нужны разрешения Bluetooth"
            requestPerms()
            return
        }
        thread {
            try {
                if (type != CONN_WIFI && type != CONN_DEMO) {
                    val a = BluetoothAdapter.getDefaultAdapter() ?: throw Exception("BT недоступен")
                    if (!a.isEnabled) {
                        runOnUi { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT) }
                        throw Exception("Включите Bluetooth и повторите")
                    }
                }
                runOnUi { txtStatus.text = "Подключение..."; txtLog.text = "..." }
                val transport = buildTransport(type)
                val mod = selectedModule()
                val brand = selectedBrand()
                // Марка PSA выбрана явно: пользователь уже в PSA-режиме, предлагать
                // «универсальный OBD» не нужно — окно PSA откроем сами.
                val psaBrandChosen = PsaOemCatalog.isPsaBrandChosen(brand?.id)
                obd.setTransport(transport)
                obd.selectModule(mod)
                obd.connect(
                    this@ConnectActivity,
                    protocolOverride = if (universalMode) ProtocolCatalog.AUTO
                    else BrandCatalog.protocolOverride(selectedEngine())
                )
                if (type != CONN_DEMO) {
                    resolveMacOrNull()?.let {
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LAST_MAC, it).apply()
                    }
                }
                val detect = if (universalMode) null else try {
                    obd.detectEcu(
                        this@ConnectActivity,
                        preferredProfileId = BrandCatalog.effectiveProfileId(brand, selectedEngine())
                    )
                } catch (e: Exception) {
                    DebugLog.w("detectEcu: ${e.message}")
                    null
                }
                val vin = if (universalMode) {
                    try {
                        obd.readVin()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    detect?.vin
                }
                var brandId = if (universalMode) "generic" else brand?.id ?: "generic"
                if (!universalMode) {
                    detect?.vin?.let { detectVin ->
                        BrandCatalog.matchByVin(this@ConnectActivity, detectVin)?.let { matched ->
                            brandId = matched.id
                            if (brand?.id != matched.id) {
                                BrandCatalog.setLastBrandId(this@ConnectActivity, matched.id)
                                runOnUi {
                                    val idx = brands.indexOfFirst { it.id == matched.id }
                                    if (idx >= 0) {
                                        suppressBrand = true
                                        spinBrand.setSelection(idx)
                                        suppressBrand = false
                                        bindModules(matched, preferModuleId = mod.id)
                                    }
                                }
                            }
                        }
                    }
                }
                ObdSession.universalSession = universalMode
                ObdSession.markConnected(
                    spinConnType.selectedItem.toString(),
                    mod.title,
                    vinValue = vin,
                    profileValue = if (universalMode) "Универсальный (OBD-II)" else detect?.profile?.title,
                    moduleIdValue = mod.id,
                    brandIdValue = brandId
                )
                ObdSession.markDetect(vin, detect?.profile)
                val fuel = if (universalMode) null else try {
                    obd.readFuelType()
                } catch (_: Exception) {
                    null
                }
                if (fuel != null) WorkLog.append("Топливо (0151): $fuel")
                runOnUi { applyFuelSuggestion(fuel) }

                // PSA больше не автодетектится здесь — отдельный PsaConnectActivity.
                var sensorCount = 0
                try {
                    ObdSession.sensorsDiscovering = true
                    if (universalMode) {
                        obd.prepareUniversalMode()
                        val found = obd.discoverUniversalSensors(full = false)
                        ObdSession.applyFoundSensors(found)
                        sensorCount = found.size
                    } else {
                        val pids = obd.discoverSupportedPids()
                        ObdSession.applySupportedPids(pids)
                        sensorCount = pids.size
                        WorkLog.append("Датчики (bitmask): $sensorCount")
                    }
                } catch (e: Exception) {
                    DebugLog.w("discover sensors: ${e.message}")
                } finally {
                    ObdSession.sensorsDiscovering = false
                }
                runOnUi {
                    txtStatus.text = when {
                        universalMode && type == CONN_DEMO -> "🎭 Демо · Универсальный режим"
                        universalMode -> "✅ Универсальный режим"
                        type == CONN_DEMO -> "🎭 Демо · ${mod.title}"
                        else -> "✅ ${mod.title}"
                    }
                    txtLog.text = buildString {
                        append("OK · ${if (universalMode) "Универсальный" else brand?.title ?: "—"} · ATSH ${mod.requestHeader}\n")
                        if (universalMode) {
                            append("Режим: AUTO протокол, broadcast 7DF, без профиля марки\n")
                            vin?.let { append("VIN: $it\n") }
                        } else {
                            detect?.notes?.forEach { append(it).append('\n') }
                            if (detect?.profile != null) {
                                append("PID профиля: ${detect.profile.pids.size}\n")
                            }
                        }
                        if (sensorCount > 0) append("Датчики: $sensorCount\n")
                        if (type == CONN_DEMO) append("Демо DTC: P0171 P0300 P0420")
                        if (!universalMode && (psaBrandChosen || PsaOemCatalog.isPsaSession())) {
                            append("\nPSA: откройте «PSA режим»")
                        }
                    }
                    refreshPsaButton()
                }
            } catch (e: Exception) {
                DebugLog.e("connect", e)
                ObdSession.disconnect()
                runOnUi { txtStatus.text = "❌ Ошибка"; txtLog.text = e.message }
            }
        }
    }

    private fun detectEcu() {
        if (!ObdSession.elmConnected) {
            txtLog.text = "Сначала подключитесь"
            return
        }
        thread {
            try {
                runOnUi { txtLog.text = "Определение ЭБУ..." }
                val result = obd.detectEcu(
                    this@ConnectActivity,
                    preferredProfileId = BrandCatalog.effectiveProfileId(
                        selectedBrand(),
                        selectedEngine()
                    )
                )
                ObdSession.markDetect(result.vin, result.profile)
                val fuel = try {
                    obd.readFuelType()
                } catch (_: Exception) {
                    null
                }
                runOnUi {
                    txtLog.text = buildString {
                        result.notes.forEach { append(it).append('\n') }
                        fuel?.let { append("Тип топлива (0151): $it\n") }
                        result.profile?.let {
                            append("Применён: ${it.title} (${it.pids.size} PID)\n")
                        }
                    }
                    applyFuelSuggestion(fuel)
                    if (result.profile != null) {
                        txtStatus.text = "✅ ${ObdSession.ecuLabel} · ${result.profile.title}"
                    }
                }
            } catch (e: Exception) {
                DebugLog.e("detectEcu", e)
                runOnUi { txtLog.text = "Ошибка детекта: ${e.message}" }
            }
        }
    }

    private fun resolveMac(): String {
        val raw = editMac.text.toString().trim().uppercase()
        if (raw.isNotBlank()) {
            if (!MAC_REGEX.matches(raw)) throw Exception("Неверный MAC")
            return raw
        }
        val pos = spinDevice.selectedItemPosition
        if (pos !in bondedList.indices) throw Exception("Выберите устройство или введите MAC")
        return bondedList[pos].address
    }

    private fun resolveMacOrNull() = try { resolveMac() } catch (_: Exception) { null }

    @SuppressLint("MissingPermission")
    private fun buildTransport(type: Int): ObdTransport = when (type) {
        CONN_DEMO -> DemoTransport()
        CONN_WIFI -> WifiTransport(
            editHost.text.toString().ifBlank { "192.168.0.10" },
            editPort.text.toString().toIntOrNull() ?: 35000
        )
        CONN_BLE -> BleTransport(this, resolveMac())
        else -> BtClassicTransport(resolveMac())
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT) refreshBonded()
    }
}
