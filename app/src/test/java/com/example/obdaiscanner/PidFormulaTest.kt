package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PidFormulaTest {

    private fun eval(expr: String, vararg bytes: Int): Double? =
        PidFormula.compile(expr)?.invoke(bytes.toList())

    @Test
    fun rawByte() {
        assertThat(eval("A", 42)).isEqualTo(42.0)
        // двухбуквенные имена — это байты 26+, а не «A, затем B»
        assertThat(eval("AB", 0x12, 0x34)).isNull()
    }

    @Test
    fun word_and_percent() {
        assertThat(eval("((A*256)+B)/4", 0x1A, 0xF8)).isEqualTo(1726.0)
        assertThat(eval("A*100/255", 255)).isEqualTo(100.0)
        assertThat(eval("(A&255)-40", 0x80)).isEqualTo(88.0)
    }

    @Test
    fun mask_over_word() {
        assertThat(eval("(1.0*(((A*256+B)&65535)))/100", 0x00, 0xFF)).isEqualTo(2.55)
    }

    @Test
    fun power_operator() {
        assertThat(eval("N^2", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3)).isEqualTo(9.0)
        // Y=байт 24, Z=25, AA=26, AB=27
        val bytes = IntArray(28) { 0 }
        bytes[24] = 1
        val expr = PidFormula.compile("(Y*256^3+Z*256^2+AA*256+AB)/1000")!!
        assertThat(expr(bytes.toList())).isEqualTo(16777.216)
    }

    @Test
    fun two_letter_variables() {
        // AA = байт 26, AB = байт 27
        val bytes = IntArray(28) { it }
        val expr = PidFormula.compile("AA*256+AB")!!
        assertThat(expr(bytes.toList())).isEqualTo(26.0 * 256 + 27)
    }

    @Test
    fun bit_test() {
        assertThat(eval("{A:7}", 0x80)).isEqualTo(1.0)
        assertThat(eval("{A:7}", 0x7F)).isEqualTo(0.0)
        assertThat(eval("{A:0}", 0x01)).isEqualTo(1.0)
    }

    @Test
    fun decimal_comma_and_signed() {
        assertThat(eval("A*0,01", 150)).isEqualTo(1.5)
        assertThat(eval("signed(A*16777216+B*65536+C*256+D)", 0xFF, 0xFF, 0xFF, 0xFF))
            .isEqualTo(-1.0)
    }

    @Test
    fun missing_byte_yields_null() {
        assertThat(eval("B", 1)).isNull()
    }

    @Test
    fun division_by_zero_is_null() {
        assertThat(eval("A/B", 10, 0)).isNull()
    }

    @Test
    fun unsupported_formulas() {
        assertThat(PidFormula.isSupported("Lookup(A::1='P':2='R')")).isFalse()
        assertThat(PidFormula.isSupported("{VAL}")).isFalse()
        assertThat(PidFormula.isSupported("[ff126b]/100")).isFalse()
        assertThat(PidFormula.isSupported("(A*100/128-100")).isFalse()
        assertThat(PidFormula.isSupported("A*256+B,0,65535")).isFalse()
        assertThat(PidFormula.isSupported("")).isFalse()
    }

    @Test
    fun supported_formulas() {
        assertThat(PidFormula.isSupported("A")).isTrue()
        assertThat(PidFormula.isSupported("0.02*(A&255)-2.54")).isTrue()
        assertThat(PidFormula.isSupported("{A:7}")).isTrue()
    }
}
