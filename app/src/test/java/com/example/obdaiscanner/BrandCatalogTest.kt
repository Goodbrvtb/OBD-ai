package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.Collator
import java.util.Locale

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

    @Test
    fun sortedForUi_genericFirst_thenAlphabetical() {
        val brands = BrandCatalog.sortedForUi(app)
        assertThat(brands.map { it.id }).containsExactlyElementsIn(BrandCatalog.all(app).map { it.id })
        assertThat(brands.first().id).isEqualTo("generic")

        val rest = brands.drop(1).map { it.title }
        val collator = Collator.getInstance(Locale("ru"))
        assertThat(rest).isEqualTo(rest.sortedWith { a, b -> collator.compare(a, b) })
    }

    @Test
    fun searchText_matchesTitleAndLatinId() {
        val haval = BrandCatalog.all(app).first { it.id == "haval" }
        assertThat(BrandCatalog.searchText(haval)).contains("Haval")
        assertThat(BrandCatalog.searchText(haval)).contains("haval")
        val gaz = BrandCatalog.all(app).first { it.id == "gaz" }
        assertThat(BrandCatalog.searchText(gaz)).contains("gaz")
    }

    @Test
    fun modelLevel_appearsOnlyWhenCatalogHasModels() {
        val psa = BrandCatalog.byId(app, "psa")!!
        val skoda = BrandCatalog.byId(app, "skoda")!!

        val psaChoices = BrandCatalog.modelChoices(psa)
        assertThat(psaChoices.first().isAuto).isTrue()
        assertThat(psaChoices.size).isEqualTo(3)

        // марка без моделей — уровень не показывается, сразу выбор блока
        assertThat(BrandCatalog.modelChoices(skoda)).isEmpty()
        assertThat(BrandCatalog.modelChoices(null)).isEmpty()
    }

    @Test
    fun engineLevel_appearsOnlyWhenModelHasEngines() {
        val vaz = BrandCatalog.byId(app, "vaz")!!
        val choices = BrandCatalog.modelChoices(vaz)
        val autoModel = choices.first()
        val realModel = choices[1]

        // «Авто» не имеет моторов — уровень скрыт
        assertThat(BrandCatalog.engineChoices(autoModel)).isEmpty()
        val engines = BrandCatalog.engineChoices(realModel)
        assertThat(engines).isNotEmpty()
        assertThat(engines.first().isAuto).isTrue()
    }

    @Test
    fun engineOverridesProfileAndProtocol() {
        val vaz = BrandCatalog.byId(app, "vaz")!!
        val models = BrandCatalog.modelChoices(vaz).drop(1)
        val allEngines = models.flatMap { BrandCatalog.engineChoices(it).drop(1) }

        // «Авто» оставляет профиль марки и не трогает протокол
        assertThat(BrandCatalog.effectiveProfileId(vaz, null)).isEqualTo("vaz_bosch")
        val autoEngine = BrandCatalog.engineChoices(models.first()).first()
        assertThat(BrandCatalog.effectiveProfileId(vaz, autoEngine)).isEqualTo("vaz_bosch")
        assertThat(BrandCatalog.protocolOverride(autoEngine)).isNull()

        // старый ЭБУ ВАЗ уходит на KWP2000, новый — на CAN
        val m797 = allEngines.first { it.id == "m797" }
        assertThat(m797.ecuProfileId).isEqualTo("vaz_bosch")
        assertThat(BrandCatalog.protocolOverride(m797)).isEqualTo(5)
        val me17 = allEngines.first { it.id == "me17" }
        assertThat(BrandCatalog.protocolOverride(me17)).isEqualTo(6)
    }

    @Test
    fun modelEngineProfilesExist() {
        val profileIds = EcuProfiles.all(app).map { it.id }
        for (brand in BrandCatalog.all(app)) {
            for (model in brand.models) {
                for (engine in model.engines) {
                    val ref = engine.ecuProfileId
                    if (ref != null) {
                        assertThat(profileIds).contains(ref)
                    }
                }
            }
        }
    }

    @Test
    fun defaultModule_isBroadcastForEveryBrand() {
        for (brand in BrandCatalog.all(app)) {
            val module = BrandCatalog.defaultModule(brand)
            assertThat(module).isNotNull()
            assertThat(module!!.id).isEqualTo(BrandCatalog.DEFAULT_MODULE_ID)
            assertThat(module.requestHeader).isEqualTo("7DF")
            assertThat(module.supportsMode03Dtc).isTrue()
        }
        assertThat(BrandCatalog.defaultModule(null)).isNull()
    }

    @Test
    fun everyCatalogEngine_hasFuelType() {
        for (brand in BrandCatalog.all(app)) {
            for (model in brand.models) {
                for (engine in model.engines) {
                    assertThat(engine.fuel).isAnyOf("petrol", "diesel")
                }
            }
        }
    }

    @Test
    fun fuelType_narrowsEngineList() {
        val psa = BrandCatalog.byId(app, "psa")!!
        val model = BrandCatalog.modelChoices(psa).first { it.id == "emp2" }

        // подходит ровно один — можно подставить автоматически
        val diesel = BrandCatalog.suggestEngine(model, "diesel")
        assertThat(diesel?.ecuProfileId).isEqualTo("psa_diesel")
        val petrol = BrandCatalog.suggestEngine(model, "petrol")
        assertThat(petrol?.ecuProfileId).isEqualTo("psa_petrol")

        // тип топлива не определён — ничего не сужаем
        assertThat(BrandCatalog.filterEngines(model, null)).isEmpty()
        assertThat(BrandCatalog.suggestEngine(model, "lpg")).isNull()
    }

    @Test
    fun fuelType_ambiguousEngines_areNotPreselected() {
        val vaz = BrandCatalog.byId(app, "vaz")!!
        val model = BrandCatalog.modelChoices(vaz).first { it.id == "granta" }

        // оба мотора бензиновые — подставлять нельзя, выбор остаётся за пользователем
        assertThat(BrandCatalog.filterEngines(model, "petrol").size).isEqualTo(2)
        assertThat(BrandCatalog.suggestEngine(model, "petrol")).isNull()
        assertThat(BrandCatalog.filterEngines(model, "diesel")).isEmpty()
    }
}
