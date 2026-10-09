package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProtocolCatalogTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun formatFor_standardNumbers() {
        assertThat(ProtocolCatalog.formatFor(0)).isEqualTo(ProtocolFormat.AUTO)
        assertThat(ProtocolCatalog.formatFor(1)).isEqualTo(ProtocolFormat.J1850)
        assertThat(ProtocolCatalog.formatFor(2)).isEqualTo(ProtocolFormat.J1850)
        assertThat(ProtocolCatalog.formatFor(3)).isEqualTo(ProtocolFormat.KWP)
        assertThat(ProtocolCatalog.formatFor(5)).isEqualTo(ProtocolFormat.KWP)
        assertThat(ProtocolCatalog.formatFor(6)).isEqualTo(ProtocolFormat.CAN11)
        assertThat(ProtocolCatalog.formatFor(7)).isEqualTo(ProtocolFormat.CAN29)
        assertThat(ProtocolCatalog.formatFor(8)).isEqualTo(ProtocolFormat.CAN11)
        assertThat(ProtocolCatalog.formatFor(9)).isEqualTo(ProtocolFormat.CAN29)
        assertThat(ProtocolCatalog.formatFor(10)).isEqualTo(ProtocolFormat.J1939)
        assertThat(ProtocolCatalog.formatFor(11)).isEqualTo(ProtocolFormat.USER_CAN)
        assertThat(ProtocolCatalog.formatFor(99)).isEqualTo(ProtocolFormat.UNKNOWN)
    }

    @Test
    fun asset_protocolsAreCompleteAndOrdered() {
        val all = ProtocolCatalog.all(app)
        assertThat(all).isNotEmpty()
        assertThat(all.map { it.id }).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        assertThat(all.map { it.id }).isInOrder()
        assertThat(all.all { it.label.isNotBlank() }).isTrue()
        assertThat(all.first().isAuto).isTrue()
    }

    @Test
    fun selectCommand_autoUsesSp0_manualUsesOwnNumber() {
        assertThat(ProtocolCatalog.byId(app, 0).selectCommand()).isEqualTo("ATSP0")
        assertThat(ProtocolCatalog.byId(app, 6).selectCommand()).isEqualTo("ATSP6")
        assertThat(ProtocolCatalog.byId(app, 12).selectCommand()).isEqualTo("ATSP12")
    }

    @Test
    fun byId_unknownNumberKeepsIdAndFormat() {
        val custom = ProtocolCatalog.byId(app, 33)
        assertThat(custom.id).isEqualTo(33)
        assertThat(custom.isAuto).isFalse()
        assertThat(custom.selectCommand()).isEqualTo("ATSP33")
    }

    @Test
    fun preference_roundTripsAndDefaultsToAuto() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        AppPrefs.setElmProtocolId(ctx, ProtocolCatalog.AUTO)
        assertThat(AppPrefs.elmProtocolId(ctx)).isEqualTo(0)

        AppPrefs.setElmProtocolId(ctx, 6)
        assertThat(AppPrefs.elmProtocolId(ctx)).isEqualTo(6)

        AppPrefs.setElmProtocolId(ctx, ProtocolCatalog.AUTO)
        assertThat(AppPrefs.elmProtocolId(ctx)).isEqualTo(0)
    }
}
