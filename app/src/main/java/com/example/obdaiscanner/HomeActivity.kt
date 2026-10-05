package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** Главное меню — connection-first IA. */
class HomeActivity : AppCompatActivity() {

    private lateinit var txtElm: TextView
    private lateinit var txtEcu: TextView
    private lateinit var txtVin: TextView
    private lateinit var txtProfile: TextView
    private lateinit var txtVehicle: TextView
    private lateinit var spinHomeVehicle: Spinner
    private lateinit var layoutMenuSections: LinearLayout
    private var homeVehicles: List<VehicleProfile> = emptyList()
    private var psaSectionTitle: View? = null
    private var psaSectionGrid: View? = null
    @Volatile private var suppressHomeVehicle = false

    private data class Tile(val titleRes: Int, val iconRes: Int, val action: () -> Unit)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        supportActionBar?.hide()

        txtElm = findViewById(R.id.txtElmStatus)
        txtEcu = findViewById(R.id.txtEcuStatus)
        txtVin = findViewById(R.id.txtVinStatus)
        txtProfile = findViewById(R.id.txtProfileStatus)
        txtVehicle = findViewById(R.id.txtVehicleStatus)
        spinHomeVehicle = findViewById(R.id.spinHomeVehicle)
        ObdSession.ensureManager()
        WorkLog.init(this)
        DebugLog.enabled = true

        spinHomeVehicle.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressHomeVehicle) return
                if (homeVehicles.isEmpty() || position !in homeVehicles.indices) return
                VehicleProfiles.setActiveId(this@HomeActivity, homeVehicles[position].id)
                txtVehicle.visibility = View.VISIBLE
                txtVehicle.text = getString(R.string.home_vehicle_line, homeVehicles[position].label())
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        layoutMenuSections = findViewById(R.id.layoutMenuSections)
        val host = layoutMenuSections
        addSection(
            host,
            R.string.home_section_connect,
            listOf(
                Tile(R.string.home_connect, android.R.drawable.ic_menu_share) {
                    startActivity(Intent(this, ConnectActivity::class.java))
                },
                Tile(R.string.home_demo, android.R.drawable.ic_menu_slideshow) {
                    startActivity(
                        Intent(this, ConnectActivity::class.java)
                            .putExtra(ConnectActivity.EXTRA_DEMO, true)
                    )
                }
            )
        )
        addSection(
            host,
            R.string.home_section_diagnose,
            listOf(
                Tile(R.string.home_sensors, android.R.drawable.ic_menu_agenda) {
                    startActivity(Intent(this, SensorsActivity::class.java))
                },
                Tile(R.string.home_chart, android.R.drawable.ic_menu_gallery) {
                    startActivity(Intent(this, ChartActivity::class.java))
                },
                Tile(R.string.home_dtc, android.R.drawable.ic_menu_info_details) {
                    startActivity(Intent(this, DtcActivity::class.java))
                },
                Tile(R.string.home_service, android.R.drawable.ic_menu_manage) {
                    startActivity(Intent(this, ServiceActivity::class.java))
                },
                Tile(R.string.home_ai, android.R.drawable.ic_menu_edit) {
                    startActivity(Intent(this, AiActivity::class.java))
                }
            )
        )
        // PSA — показываем только при подключении и марке PSA
        val psaViews = addSectionReturning(
            host,
            R.string.home_section_psa,
            listOf(
                Tile(R.string.home_psa, android.R.drawable.ic_menu_compass) {
                    startActivity(Intent(this, PsaActivity::class.java))
                }
            )
        )
        psaSectionTitle = psaViews.first
        psaSectionGrid = psaViews.second
        psaSectionTitle?.visibility = View.GONE
        psaSectionGrid?.visibility = View.GONE
        addSection(
            host,
            R.string.home_section_logs,
            listOf(
                Tile(R.string.home_work_log, android.R.drawable.ic_menu_sort_by_size) {
                    startActivity(Intent(this, WorkLogActivity::class.java))
                },
                Tile(R.string.home_trip, android.R.drawable.ic_menu_directions) {
                    startActivity(Intent(this, TripActivity::class.java))
                },
                Tile(R.string.home_debug_log, android.R.drawable.ic_menu_recent_history) {
                    startActivity(Intent(this, DebugLogActivity::class.java))
                }
            )
        )
        addSection(
            host,
            R.string.home_section_more,
            listOf(
                Tile(R.string.home_settings, android.R.drawable.ic_menu_preferences) {
                    startActivity(Intent(this, SettingsActivity::class.java))
                },
                Tile(R.string.home_about, android.R.drawable.ic_menu_help) {
                    AppGuide.showAboutDialog(this)
                }
            )
        )

        findViewById<android.widget.Button>(R.id.btnDisconnect).setOnClickListener {
            ObdSession.disconnect()
            refreshStatus()
            Toast.makeText(this, R.string.toast_disconnected, Toast.LENGTH_SHORT).show()
        }
    }

    private fun addSection(host: LinearLayout, titleRes: Int, tiles: List<Tile>) {
        addSectionReturning(host, titleRes, tiles)
    }

    private fun addSectionReturning(
        host: LinearLayout,
        titleRes: Int,
        tiles: List<Tile>
    ): Pair<View, View> {
        val title = layoutInflater.inflate(R.layout.item_home_section, host, false) as TextView
        title.setText(titleRes)
        host.addView(title)

        val grid = layoutInflater.inflate(R.layout.item_home_grid, host, false) as GridLayout
        tiles.forEach { tile ->
            val label = getString(tile.titleRes)
            val cell = layoutInflater.inflate(R.layout.item_home_tile, grid, false)
            cell.findViewById<ImageView>(R.id.imgIcon).setImageResource(tile.iconRes)
            cell.findViewById<TextView>(R.id.txtLabel).text = label
            cell.contentDescription = getString(R.string.cd_home_tile, label)
            cell.setOnClickListener { tile.action() }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setGravity(Gravity.FILL)
            }
            grid.addView(cell, lp)
        }
        host.addView(grid)
        return title to grid
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun reloadHomeVehicles() {
        homeVehicles = VehicleProfiles.all(this)
        suppressHomeVehicle = true
        if (homeVehicles.isEmpty()) {
            spinHomeVehicle.adapter = SpinnerAdapters.of(this, listOf(getString(R.string.home_vehicle_none)))
            txtVehicle.visibility = View.GONE
        } else {
            spinHomeVehicle.adapter = SpinnerAdapters.of(this, homeVehicles.map { it.label() })
            val aid = VehicleProfiles.activeId(this)
            val idx = homeVehicles.indexOfFirst { it.id == aid }.takeIf { it >= 0 } ?: 0
            spinHomeVehicle.setSelection(idx)
            txtVehicle.visibility = View.VISIBLE
            txtVehicle.text = getString(R.string.home_vehicle_line, homeVehicles[idx].label())
        }
        suppressHomeVehicle = false
    }

    private fun refreshStatus() {
        val elmOk = ObdSession.elmConnected
        val ok = ContextCompat.getColor(this, R.color.obd_ok)
        val err = ContextCompat.getColor(this, R.color.obd_error)
        val warn = ContextCompat.getColor(this, R.color.obd_warn)
        val muted = ContextCompat.getColor(this, R.color.obd_muted)

        if (elmOk) {
            txtElm.text = getString(R.string.home_elm_connected, ObdSession.connLabel)
            txtElm.setTextColor(ok)
            txtEcu.text = getString(R.string.home_ecu_line, ObdSession.ecuLabel)
            txtEcu.setTextColor(if (ObdSession.ecuLabel == "—") warn else ok)
        } else {
            txtElm.setText(R.string.home_elm_disconnected)
            txtElm.setTextColor(err)
            txtEcu.text = getString(R.string.home_ecu_line, "—")
            txtEcu.setTextColor(muted)
        }

        reloadHomeVehicles()
        txtVehicle.setTextColor(muted)

        val vin = ObdSession.vin
        if (!vin.isNullOrBlank()) {
            txtVin.visibility = View.VISIBLE
            txtVin.text = getString(R.string.home_vin_line, vin)
            txtVin.setTextColor(ok)
        } else {
            txtVin.visibility = View.GONE
        }

        val profile = ObdSession.profileLabel
        if (elmOk && profile.isNotBlank() && profile != "—") {
            txtProfile.visibility = View.VISIBLE
            txtProfile.text = getString(R.string.home_profile_line, profile)
            txtProfile.setTextColor(muted)
        } else {
            txtProfile.visibility = View.GONE
        }

        val showPsa = elmOk && PsaOemCatalog.isPsaSession()
        psaSectionTitle?.visibility = if (showPsa) View.VISIBLE else View.GONE
        psaSectionGrid?.visibility = if (showPsa) View.VISIBLE else View.GONE
    }
}
