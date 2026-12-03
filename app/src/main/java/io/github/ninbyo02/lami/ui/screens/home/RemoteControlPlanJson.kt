package io.github.ninbyo02.lami.ui.screens.home

/**
 * Bounded RFC JSON syntax validation before org.json's platform-dependent parser. Duplicate
 * decoded keys are rejected per object, including equivalent Unicode escapes. This validator
 * neither extracts objects nor interprets tool names, and the ordinary schema checks still run.
 */
internal fun validateRemoteControlPlanJson(source: String) {
    require(source.length <= 16_384)
    RemoteControlPlanJsonReader(source).validate()
}

private class RemoteControlPlanJsonReader(private val source: String) {
    private var index = 0

    fun validate() {
        value(0)
        whitespace()
        require(index == source.length)
    }

    private fun value(depth: Int) {
        require(depth <= 16)
        whitespace()
        when (peek()) {
            '{' -> objectValue(depth)
            '[' -> arrayValue(depth)
            '"' -> quoted()
            't' -> literal("true")
            'f' -> literal("false")
            'n' -> literal("null")
            '-', in '0'..'9' -> number()
            else -> throw IllegalArgumentException("Invalid JSON value")
        }
    }

    private fun objectValue(depth: Int) {
        expect('{'); whitespace()
        if (peek() == '}') { index++; return }
        val keys = HashSet<String>()
        while (true) {
            whitespace()
            require(keys.add(quoted()))
            whitespace(); expect(':'); value(depth + 1); whitespace()
            if (peek() == '}') { index++; return }
            expect(',')
        }
    }

    private fun arrayValue(depth: Int) {
        expect('['); whitespace()
        if (peek() == ']') { index++; return }
        while (true) {
            value(depth + 1); whitespace()
            if (peek() == ']') { index++; return }
            expect(',')
        }
    }

    private fun quoted(): String {
        expect('"')
        val result = StringBuilder()
        while (index < source.length) {
            val character = source[index++]
            when (character) {
                '"' -> return result.toString()
                '\\' -> {
                    require(index < source.length)
                    when (val escaped = source[index++]) {
                        '"', '\\', '/' -> result.append(escaped)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000C')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            require(index + 4 <= source.length)
                            var code = 0
                            repeat(4) {
                                val hex = when (val digit = source[index++]) {
                                    in '0'..'9' -> digit - '0'
                                    in 'a'..'f' -> digit - 'a' + 10
                                    in 'A'..'F' -> digit - 'A' + 10
                                    else -> -1
                                }
                                require(hex >= 0)
                                code = code * 16 + hex
                            }
                            result.append(code.toChar())
                        }
                        else -> throw IllegalArgumentException("Invalid JSON escape")
                    }
                }
                else -> { require(character >= ' '); result.append(character) }
            }
        }
        throw IllegalArgumentException("Unterminated JSON string")
    }

    private fun number() {
        if (peek() == '-') index++
        if (peek() == '0') index++ else {
            require(peek() in '1'..'9')
            while (peek() in '0'..'9') index++
        }
        if (peek() == '.') { index++; digits() }
        if (peek() == 'e' || peek() == 'E') {
            index++
            if (peek() == '+' || peek() == '-') index++
            digits()
        }
    }

    private fun digits() {
        require(peek() in '0'..'9')
        while (peek() in '0'..'9') index++
    }

    private fun literal(text: String) { require(source.startsWith(text, index)); index += text.length }
    private fun whitespace() { while (index < source.length && peek() in " \t\r\n") index++ }
    private fun peek(): Char = source.getOrNull(index) ?: '\u0000'
    private fun expect(character: Char) { require(peek() == character); index++ }
}
