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
class ElmInitCatalogTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ElmInitCatalog.setSelectedId(app, ElmInitCatalog.AUTO)
        ElmInitCatalog.setCustomText(app, "")
    }

    @Test
    fun presetsLoad() {
        val presets = ElmInitCatalog.presets(app)
        assertThat(presets.size).isAtLeast(40)
        assertThat(presets.map { it.id }).contains("vaz_yanvar_511")
        val vaz = presets.first { it.id == "vaz_yanvar_511" }
        assertThat(vaz.protocol).isEqualTo("KWP2000")
        assertThat(ElmInitCatalog.splitSequence(vaz.sequence))
            .containsExactly("ATSP5", "ATIB10", "ATSH8110F1", "ATST10", "ATSW00")
            .inOrder()
    }

    @Test
    fun splitSequence_handlesLiteralBackslashN() {
        assertThat(ElmInitCatalog.splitSequence("atsp5\\natsh8111f1\\natsw00"))
            .containsExactly("ATSP5", "ATSH8111F1", "ATSW00").inOrder()
    }

    @Test
    fun splitSequence_fixesSiteTypos() {
        // на сайте встречается ATSP5/nATSH8111F1/nATSW00
        assertThat(ElmInitCatalog.splitSequence("ATSP5/nATSH8111F1/nATSW00"))
            .containsExactly("ATSP5", "ATSH8111F1", "ATSW00").inOrder()
        assertThat(ElmInitCatalog.splitSequence("ATSH 8110F1"))
            .containsExactly("ATSH8110F1")
        assertThat(ElmInitCatalog.splitSequence("ATSH8110F1,ATSW00"))
            .containsExactly("ATSH8110F1", "ATSW00").inOrder()
    }

    @Test
    fun splitSequence_dropsAppOwnedModes() {
        assertThat(ElmInitCatalog.splitSequence("ATZ\\nATWS\\nATD\\nATE0\\nATL0\\nATS0\\nATH0\\nATSP5"))
            .containsExactly("ATSP5")
    }

    @Test
    fun commands_autoUsesPidSetInit() {
        ElmInitCatalog.setSelectedId(app, ElmInitCatalog.AUTO)
        assertThat(ElmInitCatalog.commands(app, "ATSP5\\nATSH817AF1"))
            .containsExactly("ATSP5", "ATSH817AF1").inOrder()
        assertThat(ElmInitCatalog.commands(app, null)).isEmpty()
    }

    @Test
    fun commands_presetOverridesSetInit() {
        ElmInitCatalog.setSelectedId(app, "sagem2000")
        assertThat(ElmInitCatalog.commands(app, "ATSP5\\nATSH817AF1"))
            .containsExactly("ATSP5", "ATSH8110F1", "ATFI", "3E").inOrder()
    }

    @Test
    fun commands_custom() {
        ElmInitCatalog.setSelectedId(app, ElmInitCatalog.CUSTOM)
        ElmInitCatalog.setCustomText(app, "ATSP6\\nATSH7E0\\nATCRA7E8")
        assertThat(ElmInitCatalog.commands(app, null))
            .containsExactly("ATSP6", "ATSH7E0", "ATCRA7E8").inOrder()
        assertThat(ElmInitCatalog.describe(app, null)).contains("ATSH7E0")
    }
}
