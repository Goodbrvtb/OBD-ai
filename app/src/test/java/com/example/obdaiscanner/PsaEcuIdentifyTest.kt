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

    @Test
    fun isPositiveFrame_acceptsPayloadByte7F() {
        // Байт 0x7F внутри payload — не негативный ответ (раньше отбраковывался).
        assertThat(PsaOemCatalog.isPositiveFrame("62D4007F7F")).isTrue()
        assertThat(PsaOemCatalog.isPositiveFrame("7E8 06 62 D4 00 7F 7F")).isTrue()
    }

    @Test
    fun isPositiveFrame_rejectsNegativeResponse() {
        assertThat(PsaOemCatalog.isPositiveFrame("7F2231")).isFalse()
        assertThat(PsaOemCatalog.isPositiveFrame("7E8 03 7F 22 31")).isFalse()
        assertThat(PsaOemCatalog.isPositiveFrame("NODATA")).isFalse()
        assertThat(PsaOemCatalog.isPositiveFrame("CAN ERROR")).isFalse()
        assertThat(PsaOemCatalog.isPositiveFrame("  ")).isFalse()
    }

    @Test
    fun isPositiveFrame_withCommand_needsOwnMarker() {
        assertThat(PsaOemCatalog.isPositiveFrame("62F080454443", "22F080")).isTrue()
        assertThat(PsaOemCatalog.isPositiveFrame("62F0FE44454D4F", "22F080")).isFalse()
        assertThat(PsaOemCatalog.isPositiveFrame("7E8 06 61 CB 80 01 00", "21CB8001")).isTrue()
    }

    @Test
    fun isPositiveFrame_mode21_accepts61FfQuirk() {
        // Лог #8: 21C38001 / 21C18001 отвечают 61FF… вместо 61C3 / 61C1.
        assertThat(
            PsaOemCatalog.isPositiveFrame("01B0:61FF006367321", "21C38001")
        ).isTrue()
        assertThat(
            PsaOemCatalog.isPositiveFrame("0110:61FF03646A581", "21C18001")
        ).isTrue()
        assertThat(PsaOemCatalog.resolvePayloadMarker(
            "01B061FF006367321".filter { it in '0'..'9' || it in 'A'..'F' },
            "21C38001"
        )).isEqualTo("61FF")
        // Штатный маркер по-прежнему предпочтительнее
        assertThat(
            PsaOemCatalog.isPositiveFrame("7E8 06 61 CB 80 01 00", "21CB8001")
        ).isTrue()
        assertThat(PsaOemCatalog.resolvePayloadMarker(
            "7E80661CB800100".filter { it in '0'..'9' || it in 'A'..'F' },
            "21CB8001"
        )).isEqualTo("61CB")
    }

    @Test
    fun payloadStart_skipsCanHeaderAndPci() {
        assertThat(PsaOemCatalog.payloadStart("62F0804544", "62F080")).isEqualTo(0)
        assertThat(PsaOemCatalog.payloadStart("7E80662F0804544", "62F080")).isEqualTo(5)
        assertThat(PsaOemCatalog.payloadStart("454443", "62F080")).isNull()
    }

    @Test
    fun extractAscii_withCanHeader() {
        val hex = "7E8 06 62 F0 80 45 44 43 31 37 43 31 30"
        assertThat(PsaOemCatalog.extractAsciiPayload(hex, "62F080")).isEqualTo("EDC17C10")
    }

    @Test
    fun identityRank_prefersFamilyOverPartNumber() {
        val ecu = PsaOemCatalog.identityRank("EDC17C10", "22F080")
        val part = PsaOemCatalog.identityRank("9678234280", "21FE")
        assertThat(ecu).isGreaterThan(part)
        assertThat(PsaOemCatalog.identityRank("DCM62", "21FE"))
            .isGreaterThan(PsaOemCatalog.identityRank("0000001234", "21FE"))
    }

    @Test
    fun identityCandidates_useFapSlice() {
        // 62F080 + 00 + "EDC17" — метка лежит в FAP-срезе 8..18, а не сразу за маркером.
        val hex = "62F08000" + "4544433137"
        val candidates = PsaOemCatalog.identityCandidates(hex, "22F080")
        assertThat(candidates.map { PsaOemCatalog.normalizeEcuLabel(it) }).contains("EDC17")
    }

    @Test
    fun buildProbePlan_includesMode21Maps() {
        // Регресс: раньше проба брала первые 24 команды каталога — все из Mode-22 карт,
        // Mode-21 карты не получали ни одного кадра.
        val mode22 = (0 until 20).map { idx ->
            PsaOemCatalog.OemProfile(
                "m22_$idx",
                "UDS $idx",
                (0 until 3).map { pid ->
                    PidDef(
                        "22D4%02X".format(idx * 3 + pid), "P$pid", "rpm", 2,
                        PidDef.Decode.MODE21, hexStart = 8, hexEnd = 12
                    )
                }
            )
        }
        val mode21 = PsaOemCatalog.OemProfile(
            "v",
            "DPF",
            listOf(PidDef("21CB8001", "ΔP", "mbar", 2, PidDef.Decode.MODE21, hexStart = 36, hexEnd = 40))
        )
        val identity = PsaOemCatalog.EcuIdentity(
            label = "DCM62", family = "DCM", sourceCmd = "21FE",
            rawByCmd = emptyMap(), preferMode22 = false
        )
        val plan = PsaOemCatalog.buildProbePlan(mode22 + mode21, identity, maxCommands = 12)
        assertThat(plan).contains("21CB8001")
        assertThat(plan.size).isAtMost(12)
        assertThat(plan).containsNoDuplicates()
    }

    @Test
    fun buildProbePlan_udsfamily_first() {
        val mode21 = PsaOemCatalog.OemProfile(
            "v", "DPF",
            listOf(PidDef("21CB8001", "ΔP", "mbar", 2, PidDef.Decode.MODE21, hexStart = 36, hexEnd = 40))
        )
        val mode22 = PsaOemCatalog.OemProfile(
            "ab", "UDS",
            listOf(PidDef("22D400", "RPM", "rpm", 2, PidDef.Decode.MODE21, hexStart = 8, hexEnd = 12))
        )
        val identity = PsaOemCatalog.EcuIdentity(
            label = "EDC17C10", family = "EDC17", sourceCmd = "22F080",
            rawByCmd = emptyMap(), preferMode22 = true
        )
        val plan = PsaOemCatalog.buildProbePlan(listOf(mode21, mode22), identity, maxCommands = 4)
        assertThat(plan.first()).isEqualTo("22D400")
    }

    @Test
    fun chooseByProbes_picksMapWithMostMatches() {
        val mode21 = PsaOemCatalog.OemProfile(
            "v", "DPF",
            (0 until 3).map { i ->
                PidDef("21CB8001", "S$i", "", 2, PidDef.Decode.MODE21, hexStart = 12, hexEnd = 14)
            }
        )
        val mode22 = PsaOemCatalog.OemProfile(
            "ab", "UDS",
            listOf(PidDef("22D400", "RPM", "rpm", 2, PidDef.Decode.MODE21, hexStart = 4, hexEnd = 6))
        )
        val frames = mapOf(
            "21CB8001" to "61CB" + "0".repeat(92),
            "22D400" to "62D4000000"
        )
        val identity = PsaOemCatalog.EcuIdentity(
            label = "—", family = "UNKNOWN", sourceCmd = "", rawByCmd = emptyMap(),
            preferMode22 = false
        )
        val chosen = PsaOemCatalog.chooseByProbes(frames, identity, listOf(mode22, mode21))
        assertThat(chosen?.id).isEqualTo("v")
    }

    @Test
    fun chooseByProbes_noFrames_returnsNull() {
        val mode21 = PsaOemCatalog.OemProfile(
            "v", "DPF",
            listOf(PidDef("21CB8001", "ΔP", "mbar", 2, PidDef.Decode.MODE21, hexStart = 36, hexEnd = 40))
        )
        val identity = PsaOemCatalog.EcuIdentity.EMPTY
        assertThat(PsaOemCatalog.chooseByProbes(emptyMap(), identity, listOf(mode21))).isNull()
    }

    @Test
    fun identityNumberFrom_fapSlices() {
        // 21FE: 3 байта по смещению 48..54 внутри кадра (после маркера 61FE).
        val frame = "61FE" + "0".repeat(44) + "660772" + "0".repeat(20)
        val number = PsaOemCatalog.identityNumberFrom(mapOf("21FE" to frame))
        assertThat(number).isEqualTo(0x660772)

        // Нулевой срез — это шум, а не identity.
        val zero = "61FE" + "0".repeat(60)
        assertThat(PsaOemCatalog.identityNumberFrom(mapOf("21FE" to zero))).isNull()

        // Негативный ответ не даёт identity.
        assertThat(PsaOemCatalog.identityNumberFrom(mapOf("21FE" to "7F2131"))).isNull()
    }

    @Test
    fun positiveFrame_rejectsStoppedAndQuestion() {
        assertThat(PsaOemCatalog.isPositiveFrame("STOPPED")).isFalse()
        assertThat(PsaOemCatalog.isPositiveFrame("?")).isFalse()
        assertThat(PsaOemCatalog.isPositiveFrame("STOPPED", "21C08001")).isFalse()
    }

    @Test
    fun looksLikePsaVin_coversAllWmi() {
        PsaOemCatalog.PSA_WMI.forEach { wmi ->
            assertThat(PsaOemCatalog.looksLikePsaVin(wmi.lowercase() + "1234567890")).isTrue()
        }
        assertThat(PsaOemCatalog.looksLikePsaVin("WVWZZZ1JZ3W386752")).isFalse()
        assertThat(PsaOemCatalog.looksLikePsaVin(null)).isFalse()
    }
}
