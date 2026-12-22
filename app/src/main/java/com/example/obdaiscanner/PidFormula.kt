package com.example.obdaiscanner

/**
 * Вычислитель формул расширенных PID — колонка `Equation` в CSV-наборе.
 *
 * Поддерживается: байты `A..Z`, `AA..ZZ`, числа (в том числе с запятой вместо точки),
 * `+ - * / ^` (степень), `&` (побитовое И), унарный минус, скобки,
 * `{X:n}` (бит n байта X) и `signed(expr)`.
 *
 * Не поддерживается, такие формулы отбрасываются при импорте: `Lookup()`, `VAL{}`,
 * ссылки на адреса памяти `[..]`, `avg()`, `ewmaf()`. Операнд-байт берётся по индексу
 * от начала payload ответа (после маркера 61xx/62xxxx).
 */
object PidFormula {

    private const val MAX_TOKENS = 512
    private val SUPPORTED_CALLS = setOf("SIGNED")
    private val DECIMAL_COMMA = Regex("(?<=\\d),(?=\\d)")

    /** Компилирует формулу; null — формула не поддерживается. */
    fun compile(expr: String): ((List<Int>) -> Double?)? {
        val eval = compileBytes(expr) ?: return null
        return { bytes -> eval(bytes.toIntArray()) }
    }

    fun isSupported(expr: String): Boolean = compileBytes(expr) != null

    private fun compileBytes(expr: String): ((IntArray) -> Double?)? {
        if (expr.isBlank()) return null
        val tokens = tokenize(expr) ?: return null
        if (tokens.isEmpty() || tokens.size > MAX_TOKENS) return null
        return try {
            val parser = Parser(tokens)
            val node = parser.parseExpression()
            if (parser.atEnd()) node else null
        } catch (_: ParseError) {
            null
        }
    }

    private class ParseError : Exception()

    private sealed class Token {
        class Num(val value: Double) : Token()
        class Var(val index: Int) : Token()
        class Bit(val index: Int, val bit: Int) : Token()
        class Op(val ch: Char) : Token()
        class Call(val name: String) : Token()
    }

    /** A..Z → 0..25, AA..ZZ → 26.., как в CSV-наборах расширенных PID. */
    private fun varIndex(name: String): Int =
        if (name.length == 1) name[0] - 'A' else 26 + (name[0] - 'A') * 26 + (name[1] - 'A')

    private fun tokenize(raw: String): List<Token>? {
        val s = raw.replace(DECIMAL_COMMA, ".")
        val out = ArrayList<Token>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() -> {
                    val start = i
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                    out += Token.Num(s.substring(start, i).toDoubleOrNull() ?: return null)
                }
                c.isLetter() -> {
                    val start = i
                    while (i < s.length && s[i].isLetter()) i++
                    val name = s.substring(start, i).uppercase()
                    var j = i
                    while (j < s.length && s[j].isWhitespace()) j++
                    if (j < s.length && s[j] == '(') {
                        if (name !in SUPPORTED_CALLS) return null
                        out += Token.Call(name)
                        i = j
                    } else {
                        if (name.length > 2 || !name.all { it in 'A'..'Z' }) return null
                        out += Token.Var(varIndex(name))
                    }
                }
                c == '{' -> {
                    val close = s.indexOf('}', i + 1)
                    if (close < 0) return null
                    val parts = s.substring(i + 1, close).split(':')
                    if (parts.size != 2) return null
                    val varName = parts[0].trim().uppercase()
                    if (varName.isEmpty() || varName.length > 2 || !varName.all { it in 'A'..'Z' }) return null
                    val bit = parts[1].trim().toIntOrNull() ?: return null
                    if (bit !in 0..31) return null
                    out += Token.Bit(varIndex(varName), bit)
                    i = close + 1
                }
                c in "+-*/^&()" -> {
                    out += Token.Op(c)
                    i++
                }
                else -> return null
            }
        }
        return out
    }

    private class Parser(private val toks: List<Token>) {

        private var pos = 0

        fun atEnd(): Boolean = pos == toks.size

        fun parseExpression(): (IntArray) -> Double? = parseAnd()

        private fun peek(): Token? = toks.getOrNull(pos)

        private fun peekOp(ch: Char): Boolean = (peek() as? Token.Op)?.ch == ch

        private fun take(): Token = toks.getOrNull(pos++) ?: throw ParseError()

        private fun parseAnd(): (IntArray) -> Double? {
            var left = parseAdd()
            while (peekOp('&')) {
                pos++
                val l = left
                val r = parseAdd()
                left = { b ->
                    val a = l(b)
                    val v = r(b)
                    if (a == null || v == null) null else (a.toLong() and v.toLong()).toDouble()
                }
            }
            return left
        }

        private fun parseAdd(): (IntArray) -> Double? {
            var left = parseMul()
            while (peekOp('+') || peekOp('-')) {
                val plus = peekOp('+')
                pos++
                val l = left
                val r = parseMul()
                left = { b ->
                    val a = l(b)
                    val v = r(b)
                    if (a == null || v == null) null else if (plus) a + v else a - v
                }
            }
            return left
        }

        private fun parseMul(): (IntArray) -> Double? {
            var left = parseUnary()
            while (peekOp('*') || peekOp('/')) {
                val divide = peekOp('/')
                pos++
                val l = left
                val r = parseUnary()
                left = { b ->
                    val a = l(b)
                    val v = r(b)
                    when {
                        a == null || v == null -> null
                        divide -> if (v == 0.0) null else a / v
                        else -> a * v
                    }
                }
            }
            return left
        }

        private fun parseUnary(): (IntArray) -> Double? {
            if (peekOp('-')) {
                pos++
                val inner = parseUnary()
                return { b -> inner(b)?.let { -it } }
            }
            return parsePow()
        }

        private fun parsePow(): (IntArray) -> Double? {
            val base = parseAtom()
            if (peekOp('^')) {
                pos++
                val exp = parseUnary()
                return { b ->
                    val x = base(b)
                    val y = exp(b)
                    if (x == null || y == null) null else Math.pow(x, y)
                }
            }
            return base
        }

        private fun parseAtom(): (IntArray) -> Double? {
            when (val t = take()) {
                is Token.Num -> {
                    val v = t.value
                    return { v }
                }
                is Token.Var -> {
                    val idx = t.index
                    return { b -> if (idx < b.size) (b[idx] and 0xFF).toDouble() else null }
                }
                is Token.Bit -> {
                    val idx = t.index
                    val bit = t.bit
                    return { b ->
                        if (idx < b.size) (((b[idx] and 0xFF) shr bit) and 1).toDouble() else null
                    }
                }
                is Token.Op -> {
                    if (t.ch != '(') throw ParseError()
                    val inner = parseExpression()
                    if (!peekOp(')')) throw ParseError()
                    pos++
                    return inner
                }
                is Token.Call -> {
                    if (!peekOp('(')) throw ParseError()
                    pos++
                    val arg = parseExpression()
                    if (!peekOp(')')) throw ParseError()
                    pos++
                    return { b -> arg(b)?.let { it.toLong().toInt().toDouble() } }
                }
            }
            throw ParseError()
        }
    }
}
