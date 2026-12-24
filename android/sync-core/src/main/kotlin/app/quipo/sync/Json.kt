package app.quipo.sync

/**
 * 极简 JSON 读写。
 *
 * 为什么不引 kotlinx.serialization 或 Gson：
 * 1. 同步格式必须跨平台逐字节可复现（Windows/Web 端要生成同样的 bundle），
 *    自己写反而更容易保证「键排序、数字格式、转义」完全一致；
 * 2. 只需要 object/array/string/number/bool/null 六种类型，200 行够用；
 * 3. 零依赖，单元测试和 Android 运行时行为完全一致。
 *
 * 约定：
 * - 对象解析为 LinkedHashMap，序列化时**按键名字典序**输出（保证哈希稳定）；
 * - 整数解析为 Long，带小数点/指数的解析为 Double；
 * - 字符串按 JSON 规范转义，非 ASCII 字符原样输出（UTF-8）。
 */
object Json {

    // ---------- 写 ----------

    fun write(value: Any?): String = StringBuilder().also { writeTo(it, value) }.toString()

    fun writeMap(map: Map<String, Any?>): String = write(map)

    private fun writeTo(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int -> sb.append(value)
            is Long -> sb.append(value)
            is Double -> sb.append(if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString())
            is Float -> sb.append(value)
            is Map<*, *> -> {
                sb.append('{')
                val keys = value.keys.map { it.toString() }.sorted()
                keys.forEachIndexed { index, key ->
                    if (index > 0) sb.append(',')
                    writeString(sb, key)
                    sb.append(':')
                    writeTo(sb, value[key])
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) sb.append(',')
                    writeTo(sb, item)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
    }

    // ---------- 读 ----------

    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.readValue()
        p.skipWs()
        require(p.pos >= p.text.length) { "JSON 尾部有多余内容，位置 ${p.pos}" }
        return v
    }

    fun parseObject(text: String): Map<String, Any?> =
        parse(text) as? Map<String, Any?> ?: error("期望 JSON 对象")

    private class Parser(val text: String) {
        var pos = 0

        fun skipWs() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun readValue(): Any? {
            skipWs()
            require(pos < text.length) { "JSON 提前结束" }
            return when (val c = text[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> if (c == '-' || c.isDigit()) readNumber() else error("非法字符 '$c'，位置 $pos")
            }
        }

        fun expect(token: String) {
            require(text.startsWith(token, pos)) { "期望 $token，位置 $pos" }
            pos += token.length
        }

        fun readObject(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // {
            skipWs()
            if (pos < text.length && text[pos] == '}') { pos++; return map }
            while (true) {
                skipWs()
                val key = readString()
                skipWs()
                require(pos < text.length && text[pos] == ':') { "期望 : 位置 $pos" }
                pos++
                map[key] = readValue()
                skipWs()
                require(pos < text.length) { "对象未闭合" }
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> error("对象内非法字符 '${text[pos]}'，位置 $pos")
                }
            }
        }

        fun readArray(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // [
            skipWs()
            if (pos < text.length && text[pos] == ']') { pos++; return list }
            while (true) {
                list += readValue()
                skipWs()
                require(pos < text.length) { "数组未闭合" }
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> error("数组内非法字符 '${text[pos]}'，位置 $pos")
                }
            }
        }

        fun readString(): String {
            require(pos < text.length && text[pos] == '"') { "期望字符串，位置 $pos" }
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                when (val c = text[pos]) {
                    '"' -> { pos++; return sb.toString() }
                    '\\' -> {
                        pos++
                        when (val esc = text[pos]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                sb.append(text.substring(pos + 1, pos + 5).toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("非法转义 \\$esc")
                        }
                        pos++
                    }
                    else -> { sb.append(c); pos++ }
                }
            }
            error("字符串未闭合")
        }

        fun readNumber(): Any {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            var isDouble = false
            if (pos < text.length && text[pos] == '.') {
                isDouble = true; pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isDouble = true; pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            return if (isDouble) raw.toDouble() else raw.toLong()
        }
    }
}
