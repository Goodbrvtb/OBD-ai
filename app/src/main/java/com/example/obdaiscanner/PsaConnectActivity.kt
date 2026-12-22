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
import kotlin.concurrent.thread

/**
 * Отдельное подключение PSA режима: BT/BLE/demo → ELM base (без ATSP0/0100) →
 * категория ЭБУ → PSA bootstrap (prot_ + сессия + identify + reco) → [PsaActivity].
 * Универсальный bitmask / discoverSupportedPids здесь не вызываются.
 */
class PsaConnectActivity : BaseScreenActivity() {

    companion object {
        const val EXTRA_DEMO = "demo"
        private const val REQ_PERMS = 41
        private const val REQ_ENABLE_BT = 42
        private const val CONN_BT = 0
        private const val CONN_BLE = 1
        private const val CONN_DEMO = 2
        private val MAC_REGEX = Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$")
    }

    private lateinit var obd: ObdManager
    private lateinit var spinConnType: Spinner
    private lateinit var spinDevice: Spinner
    private lateinit var spinEcu: Spinner
    private lateinit var layoutBt: View
    private lateinit var editMac: EditText
    private lateinit var txtStatus: TextView
    private lateinit var txtLog: TextView
    private var bondedList: List<BluetoothDevice> = emptyList()
    @Volatile private var connecting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_psa_connect), R.layout.content_psa_connect)
        obd = ObdSession.ensureManager()
        WorkLog.init(this)
        PsaOemCatalog.ensureLoaded(this)

        spinConnType = findViewById(R.id.spinPsaConnType)
        layoutBt = findViewById(R.id.layoutPsaBt)
        spinDevice = findViewById(R.id.spinPsaDevice)
        spinEcu = findViewById(R.id.spinPsaEcu)
        editMac = findViewById(R.id.editPsaMac)
        txtStatus = findViewById(R.id.txtPsaConnectStatus)
        txtLog = findViewById(R.id.txtPsaConnectLog)

        AppPrefs.prefs(this).getString(AppPrefs.KEY_LAST_MAC, null)?.let {
            if (!it.isNullOrBlank()) editMac.setText(it)
        }

        spinConnType.adapter = SpinnerAdapters.of(
            this,
            listOf("Bluetooth Classic", "Bluetooth LE", getString(R.string.psa_connect_demo))
        )
        spinConnType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                layoutBt.visibility = if (pos == CONN_DEMO) View.GONE else View.VISIBLE
                if (pos == CONN_BT || pos == CONN_BLE) refreshBonded()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        spinEcu.adapter = SpinnerAdapters.of(this, PsaChannels.ECU_NAMES)
        val cat = PsaOemCatalog.ecuCategory.coerceIn(0, PsaChannels.ECU_NAMES.lastIndex)
        spinEcu.setSelection(cat)

        spinDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos in bondedList.indices) editMac.setText(bondedList[pos].address)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnPsaRefreshDevices).setOnClickListener { refreshBonded() }
        findViewById<Button>(R.id.btnPsaConnect).setOnClickListener { connect() }
        findViewById<Button>(R.id.btnPsaDisconnect).setOnClickListener {
            ObdSession.disconnect()
            txtStatus.setText(R.string.psa_connect_idle)
            txtLog.setText(R.string.psa_disconnect_done)
        }

        requestPerms()
        if (intent.getBooleanExtra(EXTRA_DEMO, false)) {
            spinConnType.setSelection(CONN_DEMO)
            Handler(Looper.getMainLooper()).postDelayed({ connect() }, 250)
        } else if (ObdSession.elmConnected && PsaOemCatalog.isPsaSession()) {
            txtStatus.text = getString(R.string.psa_connect_already, ObdSession.ecuLabel)
            txtLog.text = PsaOemCatalog.activeChannel.label
        }
    }

    private fun connect() {
        if (connecting) return
        val type = spinConnType.selectedItemPosition
        if (type != CONN_DEMO && !hasPerms()) {
            txtLog.setText(R.string.psa_connect_need_bt_perm)
            requestPerms()
            return
        }
        connecting = true
        val category = spinEcu.selectedItemPosition.coerceIn(0, PsaChannels.ECU_NAMES.lastIndex)
        thread(name = "psa-connect") {
            try {
                if (type != CONN_DEMO) {
                    val a = BluetoothAdapter.getDefaultAdapter()
                        ?: throw Exception(getString(R.string.psa_connect_bt_unavailable))
                    if (!a.isEnabled) {
                        runOnUi {
                            startActivityForResult(
                                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                                REQ_ENABLE_BT
                            )
                        }
                        throw Exception(getString(R.string.psa_connect_enable_bt))
                    }
                }
                ObdSession.releasePoll(PollOwner.Sensors)
                runOnUi {
                    txtStatus.setText(R.string.psa_connect_linking)
                    txtLog.text = "…"
                }

                if (!ObdSession.elmConnected || type == CONN_DEMO) {
                    val transport = buildTransport(type)
                    obd.setTransport(transport)
                    // PSA режим: без ATSP0 / 0100 — канал задаёт bootstrap.
                    obd.connectForPsaMode(this@PsaConnectActivity)
                    if (type != CONN_DEMO) {
                        resolveMacOrNull()?.let { mac ->
                            AppPrefs.prefs(this@PsaConnectActivity).edit()
                                .putString(AppPrefs.KEY_LAST_MAC, mac).apply()
                        }
                    }
                }

                ObdSession.markConnected(
                    spinConnType.selectedItem.toString(),
                    PsaChannels.ECU_NAMES[category],
                    moduleIdValue = "psa",
                    brandIdValue = PsaOemCatalog.BRAND_ID
                )
                BrandCatalog.setLastBrandId(this@PsaConnectActivity, PsaOemCatalog.BRAND_ID)

                runOnUi { txtStatus.setText(R.string.psa_detecting_ecu) }
                val boot = PsaOemCatalog.psaBootstrap(this@PsaConnectActivity, obd, category)
                    ?: throw Exception(getString(R.string.psa_connect_bus_busy))

                runOnUi {
                    when {
                        boot.channelVerified && boot.identity.isKnown -> {
                            txtStatus.text = getString(
                                R.string.psa_connect_ok_verified,
                                boot.identity.label,
                                boot.profile.id
                            )
                        }
                        boot.channelVerified && !boot.identity.isKnown -> {
                            txtStatus.setText(R.string.psa_ecu_unsupported)
                        }
                        else -> {
                            txtStatus.setText(R.string.psa_ecu_silent)
                        }
                    }
                    txtLog.text = boot.note
                    startActivity(Intent(this@PsaConnectActivity, PsaActivity::class.java))
                }
            } catch (e: Exception) {
                DebugLog.e("psaConnect", e)
                runOnUi {
                    txtStatus.setText(R.string.psa_connect_error)
                    txtLog.text = e.message
                }
            } finally {
                connecting = false
            }
        }
    }

    private fun hasPerms(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestPerms() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                perms += Manifest.permission.BLUETOOTH_CONNECT
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                perms += Manifest.permission.BLUETOOTH_SCAN
            }
        } else if (
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), REQ_PERMS)
        } else {
            refreshBonded()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            refreshBonded()
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshBonded() {
        if (!hasPerms()) {
            spinDevice.adapter = SpinnerAdapters.of(this, listOf(getString(R.string.psa_connect_no_perm)))
            bondedList = emptyList()
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) {
            spinDevice.adapter = SpinnerAdapters.of(this, listOf(getString(R.string.psa_connect_bt_off)))
            bondedList = emptyList()
            return
        }
        bondedList = adapter.bondedDevices.sortedBy { it.name ?: it.address }
        val labels = if (bondedList.isEmpty()) {
            listOf(getString(R.string.psa_connect_no_devices))
        } else {
            bondedList.map { "${it.name ?: "?"}  ${it.address}" }
        }
        spinDevice.adapter = SpinnerAdapters.of(this, labels)
        val prefer = editMac.text.toString().trim()
        val idx = bondedList.indexOfFirst { it.address.equals(prefer, true) }
        if (idx >= 0) spinDevice.setSelection(idx)
        else if (bondedList.isNotEmpty()) editMac.setText(bondedList[0].address)
    }

    private fun resolveMac(): String {
        val raw = editMac.text.toString().trim().uppercase()
        if (raw.isNotBlank()) {
            if (!MAC_REGEX.matches(raw)) throw Exception(getString(R.string.psa_connect_bad_mac))
            return raw
        }
        val pos = spinDevice.selectedItemPosition
        if (pos !in bondedList.indices) throw Exception(getString(R.string.psa_connect_pick_device))
        return bondedList[pos].address
    }

    private fun resolveMacOrNull() = try {
        resolveMac()
    } catch (_: Exception) {
        null
    }

    @SuppressLint("MissingPermission")
    private fun buildTransport(type: Int): ObdTransport = when (type) {
        CONN_DEMO -> DemoTransport()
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
