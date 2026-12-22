package com.example.visualrecorder.hive.core

/**
 * RFC 8785（JCS）受限子集，HiveLink v0.3 §9.1：
 * - 只允许 null / 布尔 / 整数（|n| <= 2^53-1）/ 字符串 / 数组 / 字符串键对象；
 * - 对象键按 UTF-16 码元排序；
 * - 无多余空白；字符串最小转义（\" \\ \b \f \n \r \t，其余 <0x20 用小写 \u00xx）；
 * - 非 ASCII 直接 UTF-8；禁止浮点、NaN/Infinity、重复键、未配对代理项。
 */
object HiveJcs {
    const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    fun dumps(value: Any?): ByteArray = dumpsString(value).toByteArray(Charsets.UTF_8)

    fun dumpsString(value: Any?): String {
        val sb = StringBuilder(128)
        writeValue(sb, value)
        return sb.toString()
    }

    /** 严格解析：拒绝重复键、浮点、NaN/Infinity、超安全整数、未配对代理项。 */
    fun loads(text: String): Any? = HiveJson.parseStrict(text)

    fun loads(bytes: ByteArray): Any? = loads(bytes.toString(Charsets.UTF_8))

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is String -> writeString(sb, value)
            is Int -> {
                checkSafe(value.toLong())
                sb.append(value)
            }
            is Long -> {
                checkSafe(value)
                sb.append(value)
            }
            is Short, is Byte -> {
                val v = (value as Number).toLong()
                checkSafe(v)
                sb.append(v)
            }
            is Float, is Double -> throw IllegalArgumentException("JCS 子集不允许浮点数")
            is Map<*, *> -> {
                val keys = ArrayList<String>(value.size)
                for (k in value.keys) {
                    if (k !is String) throw IllegalArgumentException("JCS 对象键必须是字符串")
                    keys.add(k)
                }
                // Kotlin/Java String.compareTo 即按 UTF-16 码元无符号比较
                keys.sortWith { a, b -> a.compareTo(b) }
                sb.append('{')
                for ((index, key) in keys.withIndex()) {
                    if (index > 0) sb.append(',')
                    writeString(sb, key)
                    sb.append(':')
                    writeValue(sb, value[key])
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
            else -> throw IllegalArgumentException("JCS 不支持的类型: ${value::class.java.name}")
        }
    }

    private fun checkSafe(v: Long) {
        if (v > MAX_SAFE_INTEGER || v < -MAX_SAFE_INTEGER) {
            throw IllegalArgumentException("JCS 整数超出安全范围")
        }
    }

    private fun writeString(sb: StringBuilder, text: String) {
        sb.append('"')
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            if (codePoint in 0xD800..0xDFFF) {
                throw IllegalArgumentException("JCS 字符串不允许未配对代理项")
            }
            when {
                codePoint == '"'.code -> sb.append("\\\"")
                codePoint == '\\'.code -> sb.append("\\\\")
                codePoint == '\b'.code -> sb.append("\\b")
                codePoint == 0x0C -> sb.append("\\f")
                codePoint == '\n'.code -> sb.append("\\n")
                codePoint == '\r'.code -> sb.append("\\r")
                codePoint == '\t'.code -> sb.append("\\t")
                codePoint < 0x20 -> {
                    val hex = "0123456789abcdef"
                    sb.append("\\u")
                    sb.append(hex[(codePoint shr 12) and 0xF])
                    sb.append(hex[(codePoint shr 8) and 0xF])
                    sb.append(hex[(codePoint shr 4) and 0xF])
                    sb.append(hex[codePoint and 0xF])
                }
                else -> sb.appendCodePoint(codePoint)
            }
            i += charCount
        }
        sb.append('"')
    }
}