package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Покрытие каталогов: марки, профили ЭБУ и уникальность WMI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CatalogCoverageTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    private fun asset(path: String): String =
        app.assets.open(path).bufferedReader().use { it.readText() }

    private fun brandNames(): List<String> {
        val arr = JSONObject(asset("vehicles/index.json")).getJSONArray("brands")
        return (0 until arr.length()).map { arr.getString(it) }
    }

    private fun profileNames(): List<String> {
        val arr = JSONObject(asset("ecu_profiles/index.json")).getJSONArray("profiles")
        return (0 until arr.length()).map { arr.getString(it) }
    }

    @Test
    fun everyIndexedCatalogLoads() {
        val brands = brandNames()
        assertThat(brands.size).isAtLeast(60)
        for (name in brands) {
            val o = JSONObject(asset("vehicles/$name"))
            assertThat(o.getString("id")).isNotEmpty()
            assertThat(o.getJSONArray("modules").length()).isAtLeast(4)
        }

        val profiles = profileNames()
        assertThat(profiles.size).isAtLeast(20)
        for (name in profiles) {
            val o = JSONObject(asset("ecu_profiles/$name"))
            assertThat(o.getString("id")).isNotEmpty()
            assertThat(o.getJSONArray("pids").length()).isAtLeast(1)
        }
    }

    @Test
    fun brandAndProfileIdsAreUnique() {
        val brandIds = brandNames().map { JSONObject(asset("vehicles/$it")).getString("id") }
        assertThat(brandIds).containsNoDuplicates()

        val profileIds = profileNames().map { JSONObject(asset("ecu_profiles/$it")).getString("id") }
        assertThat(profileIds).containsNoDuplicates()
    }

    @Test
    fun vinPrefixesAreUniqueAcrossBrands() {
        val seen = mutableMapOf<String, String>()
        for (name in brandNames()) {
            val brand = JSONObject(asset("vehicles/$name"))
            val id = brand.getString("id")
            val prefixes = brand.optJSONArray("vinPrefixes")
            for (i in 0 until (prefixes?.length() ?: 0)) {
                val wmi = prefixes!!.getString(i)
                val owner = seen.putIfAbsent(wmi, id)
                assertThat(owner).isNull()
            }
        }
    }

    @Test
    fun everyBrandPointsToExistingProfile() {
        val profileIds = profileNames().map { JSONObject(asset("ecu_profiles/$it")).getString("id") }
        for (name in brandNames()) {
            val ref = JSONObject(asset("vehicles/$name")).optString("ecuProfileId")
            if (ref.isNotBlank()) assertThat(profileIds).contains(ref)
        }
    }

    @Test
    fun matchByVin_existingAndNewFixtures() {
        assertThat(BrandCatalog.matchByVin(app, "VF3DEMO0AI0SCAN01")?.id).isEqualTo("psa")
        assertThat(BrandCatalog.matchByVin(app, "WVWZZZ1JZ3W386752")?.id).isEqualTo("vw")
        assertThat(BrandCatalog.matchByVin(app, "WAUZZZ8V0A1234567")?.id).isEqualTo("audi")
        assertThat(BrandCatalog.matchByVin(app, "XTA21100000000000")?.id).isEqualTo("vaz")
        assertThat(BrandCatalog.matchByVin(app, "TMBJJ7NE0K0123456")?.id).isEqualTo("skoda")
        assertThat(BrandCatalog.matchByVin(app, "WBA8E11020K123456")?.id).isEqualTo("bmw")
        assertThat(BrandCatalog.matchByVin(app, "KNAGN418BF5123456")?.id).isEqualTo("kia")
        assertThat(BrandCatalog.matchByVin(app, "LGWEF6A50NH123456")?.id).isEqualTo("haval")
        assertThat(BrandCatalog.matchByVin(app, "YV1DZA8C0H1234567")?.id).isEqualTo("volvo")
    }
}
