package com.lilithivey.ember

// Arithmetic is not a plugin lookup. Numbers do not need internet access.
internal object LocalCalculator {
    /** Tiny arithmetic evaluator. The model is bad at math; this isn't.
     *  Inner class because Kotlin local functions can't forward-reference
     *  each other, and this parser is nothing but mutual recursion. */
    private class CalcParser(private val tokens: List<String>) {
        private var pos = 0
        private fun peek(): String? = tokens.getOrNull(pos)
        fun parseExpr(): Double {
            var v = parseTerm()
            while (peek() == "+" || peek() == "-") {
                val op = tokens[pos++]
                val rhs = parseTerm()
                v = if (op == "+") v + rhs else v - rhs
            }
            return v
        }
        private fun parseTerm(): Double {
            var v = parseFactor()
            while (peek() == "*" || peek() == "/") {
                val op = tokens[pos++]
                val rhs = parseFactor()
                v = if (op == "*") v * rhs else { require(rhs != 0.0) { "Division by zero" }; v / rhs }
            }
            return v
        }
        private fun parseFactor(): Double {
            val base = when (val t = tokens.getOrNull(pos++)) {
                "(" -> { val v = parseExpr(); require(peek() == ")") { "Unbalanced parens" }; pos++; v }
                "-" -> -parseFactor()
                "+" -> parseFactor()
                null -> error("Bad expression")
                else -> t.toDoubleOrNull() ?: error("Bad token: $t")
            }
            // ^ exists. 2^10 is 1024, not 2. v1.6 disagreed, silently.
            return if (peek() == "^") { pos++; Math.pow(base, parseFactor()) } else base
        }
        fun atEnd(): Boolean = pos >= tokens.size
    }

    fun evaluate(expr: String): Double {
        val cleaned = expr.trim()
        require(cleaned.isNotEmpty()) { "Empty expression" }
        val tokens = Regex("\\d+\\.?\\d*|\\.\\d+|[+\\-*/()^]").findAll(cleaned).map { it.value }.toList()
        // Trailing garbage is an error, not a rounding suggestion.
        require(tokens.joinToString("") == cleaned.replace(" ", "")) { "Unrecognized characters in: $expr" }
        val parser = CalcParser(tokens)
        val v = parser.parseExpr()
        require(parser.atEnd()) { "Trailing garbage in: $expr" }
        require(v.isFinite()) { "Result is not finite" }
        return v
    }

}
