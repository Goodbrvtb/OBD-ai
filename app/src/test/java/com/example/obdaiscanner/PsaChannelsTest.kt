package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith

/**
 * Каналы OEM-диагностики PSA: таблица из FAP (`6A8/665`, `8110F1`, OBD-фолбэки).
 */
@RunWith(RobolectricTestRunner::class)
class PsaChannelsTest {

    @Test
    fun canTable_matchesFapEcuIds() {
        assertThat(PsaChannels.CAN_INJECTION.header).isEqualTo("6A8")
        assertThat(PsaChannels.CAN_INJECTION.filter).isEqualTo("665")
        assertThat(PsaChannels.CAN_INJECTION.fcHeader).isEqualTo("6A8")
        assertThat(PsaChannels.CAN_GEARBOX.header).isEqualTo("6A9")
        assertThat(PsaChannels.CAN_GEARBOX.filter).isEqualTo("689")
        assertThat(PsaChannels.ECU_NAMES).hasSize(9)
    }

    @Test
    fun canChannel_needsManualFlowControl() {
        val ch = PsaChannels.CAN_INJECTION
        assertThat(ch.isCan).isTrue()
        assertThat(ch.protocol).isEqualTo(6)
        assertThat(ch.testerPresent).isEqualTo("3E00")
    }

    @Test
    fun kwpChannel_hasFastInitAndKwpTesterPresent() {
        val ch = PsaChannels.kwpFast()
        assertThat(ch.isCan).isFalse()
        assertThat(ch.fastInit).isTrue()
        assertThat(ch.header).isEqualTo("8110F1")
        assertThat(ch.testerPresent).isEqualTo("3E")
    }

    @Test
    fun candidates_canFirst_whenProtocolUnknown() {
        val list = PsaChannels.candidates(category = 0, protocol = null)
        assertThat(list.first().id).isEqualTo("can-6a8")
        assertThat(list.map { it.id }).containsAtLeast("can-6a8-nofilter", "obd-7df", "obd-7e0")
    }

    @Test
    fun candidates_klineFirst_whenProtocolIsKwp() {
        val list = PsaChannels.candidates(category = 0, protocol = "5")
        assertThat(list.first().id).isEqualTo("kwp-fast")
        // OBD-канал остаётся в списке — без него не будет фолбэка
        assertThat(list.map { it.id }).contains("obd-7df")
    }

    @Test
    fun candidates_preferredChannelGoesFirst() {
        val list = PsaChannels.candidates(category = 0, protocol = "6", preferredId = "obd-7e0")
        assertThat(list.first().id).isEqualTo("obd-7e0")
    }

    @Test
    fun candidates_deep_coversAllNineEcuIds() {
        val list = PsaChannels.candidates(category = 0, protocol = "6", deep = true)
        val headers = list.filter { it.isCan && it.filter != null }.map { it.header }
        assertThat(headers).containsExactly(
            "6A8", "765", "76D", "6AD", "6B5", "6C1", "75F", "760", "6A9"
        )
    }

    @Test
    fun withoutFilter_keepsHeaderButDropsAtrca() {
        val ch = PsaChannels.withoutFilter(PsaChannels.CAN_INJECTION)
        assertThat(ch.header).isEqualTo("6A8")
        assertThat(ch.filter).isNull()
        assertThat(ch.id).isEqualTo("can-6a8-nofilter")
    }

    @Test
    fun categoryOf_gearboxMapUsesGearboxChannel() {
        val gearbox = PsaOemCatalog.OemProfile(
            id = "g1", title = "BVA", pids = emptyList(), category = PsaChannels.CATEGORY_GEARBOX
        )
        val engine = PsaOemCatalog.OemProfile(
            id = "v", title = "EDC17", pids = emptyList(), category = PsaChannels.CATEGORY_INJECTION
        )
        assertThat(PsaChannels.categoryOf(gearbox)).isEqualTo(PsaChannels.CATEGORY_GEARBOX)
        assertThat(PsaChannels.categoryOf(engine)).isEqualTo(PsaChannels.CATEGORY_INJECTION)
        assertThat(PsaChannels.categoryOf(null)).isEqualTo(PsaChannels.CATEGORY_INJECTION)
    }
}
