package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrandCatalogTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun all_loadsAtLeastFiveBrands() {
        val brands = BrandCatalog.all(app)
        assertThat(brands.size).isAtLeast(5)
        assertThat(brands.map { it.id }).containsAtLeast("generic", "psa", "vw", "audi", "vaz")
    }

    @Test
    fun matchByVin_wmiFixtures() {
        assertThat(BrandCatalog.matchByVin(app, "VF3DEMO0AI0SCAN01")?.id).isEqualTo("psa")
        assertThat(BrandCatalog.matchByVin(app, "WVWZZZ1JZ3W386752")?.id).isEqualTo("vw")
        assertThat(BrandCatalog.matchByVin(app, "WAUZZZ8V0A1234567")?.id).isEqualTo("audi")
        assertThat(BrandCatalog.matchByVin(app, "XTA21100000000000")?.id).isEqualTo("vaz")
        assertThat(BrandCatalog.matchByVin(app, "XX")).isNull()
    }
}
