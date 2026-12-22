package com.example.visualrecorder.hive.core

/**
 * 纯 Kotlin 的最小 JSON 解析/序列化（不依赖 org.json / Gson，JVM 自测可直接运行）。
 *
 * - 支持 null / Boolean / 整数(Long) / 浮点(Double) / 字符串 / 数组 / 对象；
 * - 对象解析结果使用 LinkedHashMap，数组使用 ArrayList；
 * - HiveJcs 会以严格模式复用这里的解析器（拒绝重复键、浮点、NaN/Infinity、未配对代理项）。
 *
 * 注意：这是 HiveJson（通用 JSON），不是 JCS。签名/摘要必须走 [HiveJcs]。
 */
object HiveJson {
    const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    fun stringify(value: Any?): String {
        val sb = StringBuilder(128)
        writeValue(sb, value)
        return sb.toString()
    }

    fun toBytes(value: Any?): ByteArray = stringify(value).toByteArray(Charsets.UTF_8)

    fun parse(text: String): Any? = Parser(text, strict = false).parse()
    fun parse(bytes: ByteArray): Any? = parse(bytes.toString(Charsets.UTF_8))

    /** 严格模式：重复键/浮点/NaN/Infinity/未配对代理项/超安全整数范围一律拒绝。 */
    internal fun parseStrict(text: String): Any? = Parser(text, strict = true).parse()

    fun parseObjectOrNull(text: String): Map<String, Any?>? {
        return runCatching { parse(text) as? Map<String, Any?> }.getOrNull()
    }

    @Suppress("UNCHECKED_CAST")
    fun asMap(value: Any?): Map<String, Any?>? {
        if (value !is Map<*, *>) return null
        for (k in value.keys) if (k !is String) return null
        return value as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun asList(value: Any?): List<Any?>? = value as? List<Any?>

    fun asString(value: Any?): String? = value as? String

    fun asBool(value: Any?): Boolean? = value as? Boolean

    /** 仅接受 JSON 整数（禁止把布尔/浮点当整数）。 */
    fun asLong(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        else -> null
    }

    fun asInt(value: Any?): Int? {
        val v = asLong(value) ?: return null
        if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) return null
        return v.toInt()
    }

    fun asDouble(value: Any?): Double? = when (value) {
        is Double -> value
        is Float -> value.toDouble()
        is Long -> value.toDouble()
        is Int -> value.toDouble()
        else -> null
    }

    fun obj(vararg pairs: Pair<String, Any?>): LinkedHashMap<String, Any?> {
        val m = LinkedHashMap<String, Any?>(pairs.size * 2)
        for ((k, v) in pairs) m[k] = v
        return m
    }

    fun deepCopy(value: Any?): Any? = when (value) {
        null, is Boolean, is String, is Long, is Int, is Double, is Float -> value
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            for ((k, v) in value) {
                if (k is String) out[k] = deepCopy(v)
            }
            out
        }
        is List<*> -> {
            val out = ArrayList<Any?>(value.size)
            for (v in value) out.add(deepCopy(v))
            out
        }
        else -> value
    }

    @Suppress("UNCHECKED_CAST")
    fun deepCopyMap(value: Map<String, Any?>?): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        if (value == null) return out
        for ((k, v) in value) out[k] = deepCopy(v)
        return out
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is String -> writeString(sb, value)
            is Int -> sb.append(value)
            is Long -> sb.append(value)
            is Short -> sb.append(value.toInt())
            is Byte -> sb.append(value.toInt())
            is Double -> {
                require(value.isFinite()) { "JSON 不支持 NaN/Infinity" }
                sb.append(java.lang.Double.toString(value))
            }
            is Float -> {
                require(value.isFinite()) { "JSON 不支持 NaN/Infinity" }
                sb.append(java.lang.Float.toString(value))
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (k !is String) throw IllegalArgumentException("JSON 对象键必须是字符串")
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k)
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, v)
                }
                sb.append(']')
            }
            is Array<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, v)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("不支持的 JSON 类型: ${value::class.java.name}")
        }
    }

    private fun writeString(sb: StringBuilder, text: String) {
        sb.append('"')
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        appendUnicodeEscape(sb, ch.code)
                    } else if (Character.isHighSurrogate(ch)) {
                        if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                            sb.append(ch).append(text[i + 1])
                            i++
                        } else {
                            appendUnicodeEscape(sb, ch.code)
                        }
                    } else if (Character.isLowSurrogate(ch)) {
                        appendUnicodeEscape(sb, ch.code)
                    } else {
                        sb.append(ch)
                    }
                }
            }
            i++
        }
        sb.append('"')
    }

    private fun appendUnicodeEscape(sb: StringBuilder, code: Int) {
        val hex = "0123456789abcdef"
        sb.append("\\u")
        sb.append(hex[(code shr 12) and 0xF])
        sb.append(hex[(code shr 8) and 0xF])
        sb.append(hex[(code shr 4) and 0xF])
        sb.append(hex[code and 0xF])
    }

    private class Parser(private val text: String, private val strict: Boolean) {
        private var pos = 0

        fun parse(): Any? {
            skipWs()
            val value = parseValue()
            skipWs()
            if (pos != text.length) fail("JSON 末尾有多余字符")
            return value
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= text.length) fail("JSON 提前结束")
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("非法 JSON 字符 '$c'")
            }
        }

        private fun parseLiteral(token: String, value: Any?): Any? {
            if (!text.startsWith(token, pos)) fail("非法字面量")
            pos += token.length
            return value
        }

        private fun parseObject(): LinkedHashMap<String, Any?> {
            pos++ // {
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') { pos++; return out }
            while (true) {
                skipWs()
                if (peek() != '"') fail("对象键必须是字符串")
                val key = parseString()
                if (strict && out.containsKey(key)) fail("重复 JSON 键: $key")
                skipWs()
                if (peek() != ':') fail("缺少冒号")
                pos++
                val value = parseValue()
                out[key] = value
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> { pos++; return out }
                    else -> fail("对象未正确结束")
                }
            }
        }

        private fun parseArray(): ArrayList<Any?> {
            pos++ // [
            val out = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') { pos++; return out }
            while (true) {
                out.add(parseValue())
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> { pos++; return out }
                    else -> fail("数组未正确结束")
                }
            }
        }

        private fun parseString(): String {
            if (peek() != '"') fail("字符串必须以引号开始")
            pos++
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) fail("字符串未闭合")
                val ch = text[pos++]
                when {
                    ch == '"' -> {
                        val s = sb.toString()
                        if (strict) validateSurrogates(s)
                        return s
                    }
                    ch == '\\' -> {
                        if (pos >= text.length) fail("转义序列未完成")
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) fail("\\u 转义不完整")
                                var code = 0
                                for (k in 0 until 4) {
                                    val d = hexValue(text[pos + k])
                                    if (d < 0) fail("\\u 转义含非法十六进制")
                                    code = (code shl 4) or d
                                }
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> fail("非法转义 \\$esc")
                        }
                    }
                    ch.code < 0x20 -> fail("字符串含未转义控制字符")
                    else -> sb.append(ch)
                }
            }
        }

        private fun validateSurrogates(s: String) {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) {
                        fail("JCS 字符串不允许未配对代理项")
                    }
                    i += 2
                } else if (Character.isLowSurrogate(c)) {
                    fail("JCS 字符串不允许未配对代理项")
                } else {
                    i++
                }
            }
        }

        private fun parseNumber(): Any {
            val start = pos
            if (peek() == '-') pos++
            if (peek() == '0') {
                pos++
                if (pos < text.length && text[pos] in '0'..'9') fail("数字不允许前导零")
            } else if (pos < text.length && text[pos] in '1'..'9') {
                while (pos < text.length && text[pos] in '0'..'9') pos++
            } else {
                fail("数字格式错误")
            }
            var isFloat = false
            if (pos < text.length && text[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= text.length || text[pos] !in '0'..'9') fail("小数点后缺少数字")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || text[pos] !in '0'..'9') fail("指数缺少数字")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val token = text.substring(start, pos)
            if (isFloat) {
                if (strict) fail("JCS 不允许浮点数")
                return token.toDoubleOrNull() ?: fail("非法浮点数")
            }
            val longVal = token.toLongOrNull() ?: fail("整数超出范围")
            if (strict && (longVal > MAX_SAFE_INTEGER || longVal < -MAX_SAFE_INTEGER)) {
                fail("JCS 整数超出 |n| <= 2^53-1 范围")
            }
            return longVal
        }

        private fun skipWs() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else '\u0000'

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private fun fail(message: String): Nothing = throw IllegalArgumentException(message)
    }
}