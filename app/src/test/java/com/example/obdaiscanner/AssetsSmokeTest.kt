package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssetsSmokeTest {

    private fun read(path: String): String {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return app.assets.open(path).bufferedReader().use { it.readText() }
    }

    @Test
    fun diagnosticModel_and_brandExtra() {
        val model = JSONObject(read("diagnostic_model.json"))
        assertThat(model.has("dtcs")).isTrue()
        assertThat(model.has("hypotheses")).isTrue()
        assertThat(model.has("sensor_rules")).isTrue()

        val extra = JSONObject(read("dtc/brand_extra.json"))
        assertThat(extra.length()).isGreaterThan(0)
        val psa = JSONObject(read("dtc/psa.json"))
        assertThat(psa.length()).isGreaterThan(40)
        assertThat(psa.has("P1435")).isTrue()
        assertThat(psa.getJSONObject("P1435").getString("title")).isNotEmpty()
    }

    @Test
    fun vehicleAndEcuIndexes() {
        val vehicles = JSONObject(read("vehicles/index.json")).getJSONArray("brands")
        assertThat(vehicles.length()).isAtLeast(5)
        for (i in 0 until vehicles.length()) {
            val name = vehicles.getString(i)
            val brand = JSONObject(read("vehicles/$name"))
            assertThat(brand.getString("id")).isNotEmpty()
            assertThat(brand.has("modules")).isTrue()
        }

        val profiles = JSONObject(read("ecu_profiles/index.json")).getJSONArray("profiles")
        assertThat(profiles.length()).isAtLeast(1)
        for (i in 0 until profiles.length()) {
            val name = profiles.getString(i)
            val p = JSONObject(read("ecu_profiles/$name"))
            assertThat(p.getString("id")).isNotEmpty()
        }
    }
}
