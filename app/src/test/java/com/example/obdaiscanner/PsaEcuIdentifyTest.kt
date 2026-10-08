package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PsaEcuIdentifyTest {

    @Test
    fun extractAscii_fromUdsF080() {
        val hex = "62F0804544433137433130"
        val ascii = PsaOemCatalog.extractAsciiPayload(hex, "62F080")
        assertThat(ascii).isEqualTo("EDC17C10")
        assertThat(PsaOemCatalog.normalizeEcuLabel(ascii!!)).isEqualTo("EDC17C10")
        assertThat(PsaOemCatalog.familyFromLabel("EDC17C10")).isEqualTo("EDC17")
    }

    @Test
    fun extractAscii_fromKwp21FE() {
        val hex = "61FE4544433137"
        val ascii = PsaOemCatalog.extractAsciiPayload(hex, PsaOemCatalog.positiveMarker("21FE"))
        assertThat(ascii).isEqualTo("EDC17")
        assertThat(PsaOemCatalog.familyFromLabel(ascii!!)).isEqualTo("EDC17")
    }

    @Test
    fun familyFromLabel_dcm_med_sid() {
        assertThat(PsaOemCatalog.familyFromLabel("DCM3.5")).isEqualTo("DCM")
        assertThat(PsaOemCatalog.familyFromLabel("MED17_4")).isEqualTo("MED17")
        assertThat(PsaOemCatalog.familyFromLabel("SID807")).isEqualTo("SID")
        assertThat(PsaOemCatalog.familyFromLabel("XYZ")).isEqualTo("UNKNOWN")
    }

    @Test
    fun scoreProfile_prefersMode22_forEdcIdentity() {
        val mode22 = PsaOemCatalog.OemProfile(
            "ab",
            "UDS",
            listOf(
                PidDef("22D400", "RPM", "rpm", 2, PidDef.Decode.MODE21, hexStart = 8, hexEnd = 12)
            )
        )
        val mode21 = PsaOemCatalog.OemProfile(
            "v",
            "DPF",
            listOf(
                PidDef("21CB8001", "ΔP", "mbar", 2, PidDef.Decode.MODE21, hexStart = 36, hexEnd = 40)
            )
        )
        val identity = PsaOemCatalog.EcuIdentity(
            label = "EDC17C10",
            family = "EDC17",
            sourceCmd = "22F080",
            rawByCmd = emptyMap(),
            preferMode22 = true
        )
        val s22 = PsaOemCatalog.scoreProfile(mode22, emptyMap(), identity)
        val s21 = PsaOemCatalog.scoreProfile(mode21, emptyMap(), identity)
        assertThat(s22).isGreaterThan(s21)
    }

    @Test
    fun scoreProfile_prefersMode21_forDcmIdentity() {
        val mode22 = PsaOemCatalog.OemProfile(
            "ab",
            "UDS",
            listOf(PidDef("22D400", "RPM", "rpm", 2, PidDef.Decode.MODE21, hexStart = 8, hexEnd = 12))
        )
        val mode21 = PsaOemCatalog.OemProfile(
            "v",
            "DPF",
            listOf(PidDef("21CB8001", "ΔP", "mbar", 2, PidDef.Decode.MODE21, hexStart = 36, hexEnd = 40))
        )
        val identity = PsaOemCatalog.EcuIdentity(
            label = "DCM62",
            family = "DCM",
            sourceCmd = "21FE",
            rawByCmd = emptyMap(),
            preferMode22 = false
        )
        assertThat(PsaOemCatalog.scoreProfile(mode21, emptyMap(), identity))
            .isGreaterThan(PsaOemCatalog.scoreProfile(mode22, emptyMap(), identity))
    }

    @Test
    fun positiveMarker_mode21_and_22() {
        assertThat(PsaOemCatalog.positiveMarker("21FE")).isEqualTo("61FE")
        assertThat(PsaOemCatalog.positiveMarker("2180")).isEqualTo("6180")
        assertThat(PsaOemCatalog.positiveMarker("22F080")).isEqualTo("62F080")
        assertThat(PsaOemCatalog.positiveMarker("22F0FE")).isEqualTo("62F0FE")
    }
}
