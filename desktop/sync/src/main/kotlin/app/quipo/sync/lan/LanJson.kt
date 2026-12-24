package app.quipo.sync.lan

/**
 * 局域网传输层自用的极简 JSON 读写。
 *
 * 为什么不直接用 `:sync` 的协议层 `Json`：传输层（端口、配对、HMAC、HttpServer）
 * 和 bundle/op 合并是两件事，保持零依赖可以让 lan 包单独编译、单独测试，
 * 也避免协议层重构时把局域网传输一起改坏。
 *
 * 只支持 JSON 的六种值：object / array / string / number / bool / null。
 * - 对象解析为 [LinkedHashMap]，序列化时按键名字典序输出（稳定、可比较）；
 * - 整数解析为 Long，带小数点/指数的解析为 Double；
 * - 非 ASCII 字符原样输出（UTF-8），不做 `\u` 转义；
 * - 解析深度上限 64，避免恶意嵌套把栈打爆。
 */
internal object LanJson {

    private const val MAX_DEPTH = 64

    /** 序列化为紧凑 JSON。Map 的 key 会转成字符串并按字典序输出。 */
    fun write(value: Any?): String = StringBuilder().also { append(it, value) }.toString()

    /** 解析任意 JSON 值；格式不合法时抛 [IllegalArgumentException]。 */
    fun parse(text: String): Any? {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd) throw IllegalArgumentException("JSON 末尾有多余内容")
        return value
    }

    /** 解析顶层对象；不是对象或格式不合法时返回 null（调用方按“坏数据”处理）。 */
    fun parseObject(text: String): Map<String, Any?>? {
        return try {
            val value = parse(text)
            if (value !is Map<*, *>) return null
            val result = LinkedHashMap<String, Any?>()
            value.forEach { (key, item) -> result[key as String] = item }
            result
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun append(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> appendString(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int -> sb.append(value)
            is Long -> sb.append(value)
            is Short -> sb.append(value)
            is Byte -> sb.append(value)
            is Double -> sb.append(doubleText(value))
            is Float -> sb.append(doubleText(value.toDouble()))
            is Map<*, *> -> {
                val entries = value.entries
                    .map { (key, item) -> (key?.toString() ?: "null") to item }
                    .sortedBy { it.first }
                sb.append('{')
                entries.forEachIndexed { index, (key, item) ->
                    if (index > 0) sb.append(',')
                    appendString(sb, key)
                    sb.append(':')
                    append(sb, item)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) sb.append(',')
                    append(sb, item)
                }
                sb.append(']')
            }
            is Array<*> -> {
                sb.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) sb.append(',')
                    append(sb, item)
                }
                sb.append(']')
            }
            else -> appendString(sb, value.toString())
        }
    }

    private fun doubleText(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return "null"
        if (value == value.toLong().toDouble() && value >= Long.MIN_VALUE.toDouble() && value <= Long.MAX_VALUE.toDouble()) {
            return value.toLong().toString()
        }
        return value.toString()
    }

    private fun appendString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch < ' ') {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val text: String) {
        private var pos = 0

        val atEnd: Boolean get() = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON 嵌套太深")
            skipWhitespace()
            if (pos >= text.length) throw IllegalArgumentException("JSON 意外结束")
            return when (val c = text[pos]) {
                '{' -> parseObjectValue(depth)
                '[' -> parseArrayValue(depth)
                '"' -> parseStringValue()
                't' -> {
                    expect("true")
                    true
                }
                'f' -> {
                    expect("false")
                    false
                }
                'n' -> {
                    expect("null")
                    null
                }
                else -> {
                    if (c == '-' || c in '0'..'9') parseNumberValue()
                    else throw IllegalArgumentException("JSON 非法字符: $c")
                }
            }
        }

        private fun parseObjectValue(depth: Int): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw IllegalArgumentException("JSON 对象的 key 必须是字符串")
                val key = parseStringValue()
                skipWhitespace()
                if (peek() != ':') throw IllegalArgumentException("JSON 对象缺少冒号")
                pos++
                map[key] = parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("JSON 对象缺少逗号或右花括号")
                }
            }
        }

        private fun parseArrayValue(depth: Int): List<Any?> {
            pos++ // [
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("JSON 数组缺少逗号或右方括号")
                }
            }
        }

        private fun parseStringValue(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) throw IllegalArgumentException("JSON 字符串未闭合")
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) throw IllegalArgumentException("JSON 转义未完成")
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
                                if (pos + 4 > text.length) throw IllegalArgumentException("JSON \\u 转义不完整")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: throw IllegalArgumentException("JSON \\u 转义非法")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("JSON 非法转义: \\$esc")
                        }
                    }
                    else -> {
                        if (c < ' ') throw IllegalArgumentException("JSON 字符串里有未转义控制字符")
                        sb.append(c)
                    }
                }
            }
        }

        private fun parseNumberValue(): Any {
            val start = pos
            if (peek() == '-') pos++
            if (pos >= text.length) throw IllegalArgumentException("JSON 数字不完整")
            when (text[pos]) {
                '0' -> pos++
                in '1'..'9' -> while (pos < text.length && text[pos] in '0'..'9') pos++
                else -> throw IllegalArgumentException("JSON 数字非法")
            }
            var isDouble = false
            if (pos < text.length && text[pos] == '.') {
                isDouble = true
                pos++
                if (pos >= text.length || text[pos] !in '0'..'9') throw IllegalArgumentException("JSON 小数非法")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isDouble = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || text[pos] !in '0'..'9') throw IllegalArgumentException("JSON 指数非法")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val token = text.substring(start, pos)
            return if (isDouble) {
                token.toDoubleOrNull() ?: throw IllegalArgumentException("JSON 数字非法")
            } else {
                token.toLongOrNull() ?: token.toDoubleOrNull() ?: throw IllegalArgumentException("JSON 数字非法")
            }
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else '\u0000'

        private fun expect(literal: String) {
            if (!text.startsWith(literal, pos)) throw IllegalArgumentException("JSON 非法字面量")
            pos += literal.length
        }
    }
}
