package io.github.wutaoll.adbautomatic.module

sealed interface ModuleJsonValue {
    data class ObjectValue(val values: Map<String, ModuleJsonValue>) : ModuleJsonValue
    data class ArrayValue(val values: List<ModuleJsonValue>) : ModuleJsonValue
    data class StringValue(val value: String) : ModuleJsonValue
    data class NumberValue(val raw: String) : ModuleJsonValue {
        fun intValueOrNull(): Int? {
            if (raw.any { it == '.' || it == 'e' || it == 'E' }) {
                return null
            }
            return raw.toIntOrNull()
        }
    }

    data class BooleanValue(val value: Boolean) : ModuleJsonValue
    data object NullValue : ModuleJsonValue
}

class ModuleJsonException(message: String) : IllegalArgumentException(message)

object ModuleJson {
    fun parse(text: String): ModuleJsonValue = Parser(text).parseDocument()

    private class Parser(private val input: String) {
        private var index = 0

        fun parseDocument(): ModuleJsonValue {
            skipWhitespace()
            val value = parseValue(0)
            skipWhitespace()
            if (index != input.length) {
                fail("Unexpected trailing content")
            }
            return value
        }

        private fun parseValue(depth: Int): ModuleJsonValue {
            if (depth > MAX_DEPTH) {
                fail("JSON nesting is too deep")
            }
            skipWhitespace()
            if (index >= input.length) {
                fail("Unexpected end of JSON")
            }
            return when (val character = input[index]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> ModuleJsonValue.StringValue(parseString())
                't' -> parseLiteral("true", ModuleJsonValue.BooleanValue(true))
                'f' -> parseLiteral("false", ModuleJsonValue.BooleanValue(false))
                'n' -> parseLiteral("null", ModuleJsonValue.NullValue)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("Unexpected character '$character'")
            }
        }

        private fun parseObject(depth: Int): ModuleJsonValue.ObjectValue {
            expect('{')
            skipWhitespace()
            val values = LinkedHashMap<String, ModuleJsonValue>()
            if (peek('}')) {
                index += 1
                return ModuleJsonValue.ObjectValue(values)
            }
            while (true) {
                skipWhitespace()
                if (!peek('"')) {
                    fail("Expected an object key")
                }
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue(depth)
                if (values.containsKey(key)) {
                    fail("Duplicate object key '$key'")
                }
                values[key] = value
                skipWhitespace()
                when {
                    peek('}') -> {
                        index += 1
                        return ModuleJsonValue.ObjectValue(values)
                    }

                    peek(',') -> index += 1
                    else -> fail("Expected ',' or '}'")
                }
            }
        }

        private fun parseArray(depth: Int): ModuleJsonValue.ArrayValue {
            expect('[')
            skipWhitespace()
            val values = mutableListOf<ModuleJsonValue>()
            if (peek(']')) {
                index += 1
                return ModuleJsonValue.ArrayValue(values)
            }
            while (true) {
                values += parseValue(depth)
                skipWhitespace()
                when {
                    peek(']') -> {
                        index += 1
                        return ModuleJsonValue.ArrayValue(values)
                    }

                    peek(',') -> index += 1
                    else -> fail("Expected ',' or ']'")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val result = StringBuilder()
            while (index < input.length) {
                val character = input[index++]
                when (character) {
                    '"' -> return result.toString()
                    '\\' -> {
                        if (index >= input.length) {
                            fail("Unterminated escape sequence")
                        }
                        when (val escaped = input[index++]) {
                            '"', '\\', '/' -> result.append(escaped)
                            'b' -> result.append('\b')
                            'f' -> result.append('\u000C')
                            'n' -> result.append('\n')
                            'r' -> result.append('\r')
                            't' -> result.append('\t')
                            'u' -> result.append(parseUnicodeEscape())
                            else -> fail("Unsupported escape sequence '\\$escaped'")
                        }
                    }

                    in '\u0000'..'\u001F' -> fail("Control character in string")
                    else -> result.append(character)
                }
            }
            fail("Unterminated string")
        }

        private fun parseUnicodeEscape(): Char {
            if (index + 4 > input.length) {
                fail("Incomplete unicode escape")
            }
            val hex = input.substring(index, index + 4)
            if (hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                fail("Invalid unicode escape")
            }
            index += 4
            return hex.toInt(16).toChar()
        }

        private fun parseNumber(): ModuleJsonValue.NumberValue {
            val start = index
            if (peek('-')) index += 1
            if (index >= input.length) {
                fail("Invalid number")
            }
            if (peek('0')) {
                index += 1
            } else if (input[index] in '1'..'9') {
                while (index < input.length && input[index] in '0'..'9') index += 1
            } else {
                fail("Invalid number")
            }
            if (peek('.')) {
                index += 1
                val fractionStart = index
                while (index < input.length && input[index] in '0'..'9') index += 1
                if (index == fractionStart) fail("Invalid number fraction")
            }
            if (peek('e') || peek('E')) {
                index += 1
                if (peek('+') || peek('-')) index += 1
                val exponentStart = index
                while (index < input.length && input[index] in '0'..'9') index += 1
                if (index == exponentStart) fail("Invalid number exponent")
            }
            return ModuleJsonValue.NumberValue(input.substring(start, index))
        }

        private fun parseLiteral(literal: String, value: ModuleJsonValue): ModuleJsonValue {
            if (!input.startsWith(literal, index)) {
                fail("Expected '$literal'")
            }
            index += literal.length
            return value
        }

        private fun skipWhitespace() {
            while (index < input.length) {
                when (input[index]) {
                    ' ', '\t', '\r', '\n' -> index += 1
                    else -> return
                }
            }
        }

        private fun expect(character: Char) {
            if (!peek(character)) {
                fail("Expected '$character'")
            }
            index += 1
        }

        private fun peek(character: Char): Boolean =
            index < input.length && input[index] == character

        private fun fail(message: String): Nothing {
            throw ModuleJsonException("$message at offset $index")
        }
    }

    private const val MAX_DEPTH = 64
}
