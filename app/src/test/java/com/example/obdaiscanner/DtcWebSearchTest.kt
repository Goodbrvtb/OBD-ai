package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DtcWebSearchTest {

    @Test
    fun query_fullProfile_includesCarCodeAndName() {
        val q = DtcWebSearch.query(
            DtcWebSearch.Parts(
                make = "Peugeot",
                model = "308",
                year = "2014",
                displacementL = "1.6",
                fuelType = VehicleProfile.FUEL_DIESEL,
                brandTitle = "PSA / Stellantis",
                ecuLabel = "Двигатель (ECM)",
                profileLabel = "Bosch EDC17"
            ),
            "p0401",
            "недостаточный поток EGR"
        )
        assertThat(q).isEqualTo(
            "Peugeot 308 2014 1.6 л дизель Двигатель (ECM) Bosch EDC17 P0401 недостаточный поток EGR"
        )
        assertThat(q).doesNotContain("PSA / Stellantis")
        assertThat(q).doesNotContain("VF3")
    }

    @Test
    fun query_emptyMake_usesBrandAndSkipsDashes() {
        val q = DtcWebSearch.query(
            DtcWebSearch.Parts(
                brandTitle = "PSA / Stellantis",
                ecuLabel = "—",
                profileLabel = "—"
            ),
            "P1435",
            "PSA: добавка FAP"
        )
        assertThat(q).isEqualTo("PSA / Stellantis P1435 PSA: добавка FAP")
    }

    @Test
    fun query_unknownTitleAndLiterSuffix_areOmitted() {
        val q = DtcWebSearch.query(
            DtcWebSearch.Parts(make = "ВАЗ", model = "2114", displacementL = "1.6 л"),
            "P9999",
            LocalDiagnosticModel.UNKNOWN_DTC_TITLE
        )
        assertThat(q).isEqualTo("ВАЗ 2114 1.6 л P9999")
    }
}
