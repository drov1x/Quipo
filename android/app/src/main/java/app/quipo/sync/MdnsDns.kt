package app.quipo.sync

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * 极简 DNS 报文编解码：只覆盖 mDNS / DNS-SD 用到的部分（PTR / SRV / TXT / A / ANY + 压缩指针解码）。
 *
 * 纯 JDK（不引 Android 类），方便 JVM 单测；与 Windows 端 `MdnsDns` 保持同一套线格式：
 * - 只处理 IPv4（与 Android 端 `localAddress` 一致）；
 * - 解码支持 RFC 1035 压缩指针，坏包一律抛 [IllegalArgumentException]，由调用方丢弃；
 * - 拒绝异常大的记录数（避免局域网里一个伪造头就让对端分配巨大列表）。
 */
internal object MdnsDns {

    const val TYPE_A = 1
    const val TYPE_PTR = 12
    const val TYPE_TXT = 16
    const val TYPE_AAAA = 28
    const val TYPE_SRV = 33
    const val TYPE_ANY = 255

    const val CLASS_IN = 1
    const val FLAG_RESPONSE = 0x8000
    const val FLAG_AUTHORITATIVE = 0x0400
    const val FLAG_CACHE_FLUSH = 0x8000
    const val FLAG_UNICAST_RESPONSE = 0x8000

    /** 单个报文里各段允许的最大记录数：远高于正常 mDNS 包，同时挡住伪造计数。 */
    private const val MAX_SECTION_RECORDS = 256

    sealed interface RData {
        data class Ptr(val target: String) : RData
        data class Srv(val priority: Int, val weight: Int, val port: Int, val target: String) : RData
        data class Txt(val entries: List<String>) : RData
        data class A(val address: String) : RData
        data class Raw(val type: Int, val bytes: ByteArray) : RData
    }

    data class Question(
        val name: String,
        val type: Int,
        val unicastResponse: Boolean = false
    )

    data class Record(
        val name: String,
        val type: Int,
        val ttlSeconds: Int,
        val data: RData,
        val cacheFlush: Boolean = false
    )

    data class Message(
        val id: Int,
        val isResponse: Boolean,
        val authoritative: Boolean,
        val questions: List<Question>,
        val answers: List<Record>,
        val authorities: List<Record>,
        val additionals: List<Record>
    )

    fun nameEquals(a: String, b: String): Boolean = a.trimEnd('.').equals(b.trimEnd('.'), ignoreCase = true)

    /** 把域名编码成 DNS label 序列（不做压缩）。 */
    fun encodeName(name: String, out: ByteArrayOutputStream) {
        val clean = name.trimEnd('.')
        if (clean.isNotEmpty()) {
            clean.split('.').forEach { label ->
                val bytes = label.toByteArray(StandardCharsets.UTF_8)
                require(bytes.size in 1..63) { "DNS label 长度非法：$label" }
                out.write(bytes.size)
                out.write(bytes)
            }
        }
        out.write(0)
    }

    /**
     * 解码域名，支持压缩指针（RFC 1035 §4.1.4）。
     * @return 小写域名（无尾点）与「当前记录内」的下一个偏移。
     */
    fun decodeName(buf: ByteArray, start: Int): Pair<String, Int> {
        val labels = ArrayList<String>()
        var offset = start
        var after = -1
        var jumps = 0
        while (true) {
            if (offset >= buf.size) throw IllegalArgumentException("DNS 名称越界")
            val len = buf[offset].toInt() and 0xFF
            if (len == 0) {
                if (after < 0) after = offset + 1
                break
            }
            if ((len and 0xC0) == 0xC0) {
                if (offset + 1 >= buf.size) throw IllegalArgumentException("DNS 压缩指针越界")
                val ptr = ((len and 0x3F) shl 8) or (buf[offset + 1].toInt() and 0xFF)
                if (after < 0) after = offset + 2
                if (++jumps > 20) throw IllegalArgumentException("DNS 压缩指针循环")
                offset = ptr
                continue
            }
            if ((len and 0xC0) != 0) throw IllegalArgumentException("不支持的 DNS label 类型")
            if (offset + 1 + len > buf.size) throw IllegalArgumentException("DNS label 越界")
            labels += String(buf, offset + 1, len, StandardCharsets.UTF_8)
            offset += 1 + len
        }
        return labels.joinToString(".").lowercase() to after
    }

    fun encodeQuery(id: Int, questions: List<Question>): ByteArray {
        val out = ByteArrayOutputStream()
        writeHeader(out, id, flags = 0, qd = questions.size, an = 0, ns = 0, ar = 0)
        questions.forEach { q ->
            encodeName(q.name, out)
            writeU16(out, q.type)
            writeU16(out, CLASS_IN or if (q.unicastResponse) FLAG_UNICAST_RESPONSE else 0)
        }
        return out.toByteArray()
    }

    fun encodeResponse(
        id: Int,
        legacy: Boolean,
        questions: List<Question>,
        answers: List<Record>,
        additionals: List<Record> = emptyList()
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val flags = FLAG_RESPONSE or FLAG_AUTHORITATIVE
        writeHeader(
            out, id, flags,
            qd = if (legacy) questions.size else 0,
            an = answers.size, ns = 0, ar = additionals.size
        )
        if (legacy) {
            questions.forEach { q ->
                encodeName(q.name, out)
                writeU16(out, q.type)
                writeU16(out, CLASS_IN)
            }
        }
        answers.forEach { writeRecord(out, it, legacy) }
        additionals.forEach { writeRecord(out, it, legacy) }
        return out.toByteArray()
    }

    private fun writeHeader(out: ByteArrayOutputStream, id: Int, flags: Int, qd: Int, an: Int, ns: Int, ar: Int) {
        writeU16(out, id)
        writeU16(out, flags)
        writeU16(out, qd)
        writeU16(out, an)
        writeU16(out, ns)
        writeU16(out, ar)
    }

    private fun writeRecord(out: ByteArrayOutputStream, rec: Record, legacy: Boolean) {
        encodeName(rec.name, out)
        writeU16(out, rec.type)
        writeU16(out, CLASS_IN or if (rec.cacheFlush && !legacy) FLAG_CACHE_FLUSH else 0)
        // 老式单播查询的响应 TTL 不超过 10 秒（RFC 6762 §6.7）
        writeU32(out, if (legacy) minOf(rec.ttlSeconds, 10) else rec.ttlSeconds)
        val body = ByteArrayOutputStream()
        when (val d = rec.data) {
            is RData.Ptr -> encodeName(d.target, body)
            is RData.Srv -> {
                writeU16(body, d.priority)
                writeU16(body, d.weight)
                writeU16(body, d.port)
                encodeName(d.target, body)
            }
            is RData.Txt -> {
                if (d.entries.isEmpty()) {
                    body.write(0)
                } else {
                    d.entries.forEach { entry ->
                        val bytes = entry.toByteArray(StandardCharsets.UTF_8)
                        require(bytes.size <= 255) { "TXT 项过长" }
                        body.write(bytes.size)
                        body.write(bytes)
                    }
                }
            }
            is RData.A -> body.write(parseIpv4(d.address))
            is RData.Raw -> body.write(d.bytes)
        }
        val bytes = body.toByteArray()
        writeU16(out, bytes.size)
        out.write(bytes)
    }

    fun decode(buf: ByteArray): Message {
        if (buf.size < 12) throw IllegalArgumentException("DNS 报文过短")
        var pos = 0
        fun u16(): Int {
            if (pos + 2 > buf.size) throw IllegalArgumentException("DNS 报文截断")
            val v = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            pos += 2
            return v
        }
        fun u32(): Long {
            if (pos + 4 > buf.size) throw IllegalArgumentException("DNS 报文截断")
            var v = 0L
            repeat(4) { v = (v shl 8) or (buf[pos++].toLong() and 0xFF) }
            return v
        }
        val id = u16()
        val flags = u16()
        val qd = u16()
        val an = u16()
        val ns = u16()
        val ar = u16()
        if (qd > MAX_SECTION_RECORDS || an > MAX_SECTION_RECORDS ||
            ns > MAX_SECTION_RECORDS || ar > MAX_SECTION_RECORDS
        ) {
            throw IllegalArgumentException("DNS 记录数异常")
        }
        val questions = ArrayList<Question>(qd)
        repeat(qd) {
            val (name, next) = decodeName(buf, pos)
            pos = next
            val type = u16()
            val cls = u16()
            questions += Question(name, type, (cls and FLAG_UNICAST_RESPONSE) != 0)
        }
        fun records(count: Int): List<Record> {
            val list = ArrayList<Record>(count)
            repeat(count) {
                val (name, next) = decodeName(buf, pos)
                pos = next
                val type = u16()
                val cls = u16()
                val ttl = u32().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val rdlen = u16()
                if (pos + rdlen > buf.size) throw IllegalArgumentException("DNS RDATA 越界")
                val rdataStart = pos
                val rdataEnd = pos + rdlen
                val data: RData = when (type) {
                    TYPE_PTR -> {
                        val (target, _) = decodeName(buf, rdataStart)
                        RData.Ptr(target)
                    }
                    TYPE_SRV -> {
                        if (rdlen < 7) throw IllegalArgumentException("SRV 数据过短")
                        val prio = ((buf[rdataStart].toInt() and 0xFF) shl 8) or (buf[rdataStart + 1].toInt() and 0xFF)
                        val weight = ((buf[rdataStart + 2].toInt() and 0xFF) shl 8) or (buf[rdataStart + 3].toInt() and 0xFF)
                        val port = ((buf[rdataStart + 4].toInt() and 0xFF) shl 8) or (buf[rdataStart + 5].toInt() and 0xFF)
                        val (target, _) = decodeName(buf, rdataStart + 6)
                        RData.Srv(prio, weight, port, target)
                    }
                    TYPE_TXT -> {
                        val entries = ArrayList<String>()
                        var p = rdataStart
                        while (p < rdataEnd) {
                            val len = buf[p].toInt() and 0xFF
                            p++
                            if (p + len > rdataEnd) break
                            entries += String(buf, p, len, StandardCharsets.UTF_8)
                            p += len
                        }
                        RData.Txt(entries)
                    }
                    TYPE_A -> {
                        if (rdlen != 4) throw IllegalArgumentException("A 数据长度不是 4")
                        RData.A(
                            listOf(
                                buf[rdataStart].toInt() and 0xFF,
                                buf[rdataStart + 1].toInt() and 0xFF,
                                buf[rdataStart + 2].toInt() and 0xFF,
                                buf[rdataStart + 3].toInt() and 0xFF
                            ).joinToString(".")
                        )
                    }
                    else -> RData.Raw(type, buf.copyOfRange(rdataStart, rdataEnd))
                }
                pos = rdataEnd
                list += Record(name, type, ttl, data, (cls and FLAG_CACHE_FLUSH) != 0)
            }
            return list
        }
        val answers = records(an)
        val authorities = records(ns)
        val additionals = records(ar)
        return Message(
            id = id,
            isResponse = (flags and FLAG_RESPONSE) != 0,
            authoritative = (flags and FLAG_AUTHORITATIVE) != 0,
            questions = questions,
            answers = answers,
            authorities = authorities,
            additionals = additionals
        )
    }

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v shr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    fun parseIpv4(text: String): ByteArray {
        val parts = text.split('.')
        require(parts.size == 4) { "IPv4 格式不对：$text" }
        return ByteArray(4) { i ->
            val v = parts[i].toIntOrNull() ?: throw IllegalArgumentException("IPv4 格式不对：$text")
            require(v in 0..255) { "IPv4 格式不对：$text" }
            v.toByte()
        }
    }
}
