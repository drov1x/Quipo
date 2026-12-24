package app.quipo.sync

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 交换包（bundle）。
 *
 * ```
 * manifest.json        元信息：格式版本、产生者、水位
 * ops/<deviceId>.jsonl 每个设备一段操作日志（可包含转发的其它设备日志）
 * CHECKSUM             每个文件内容的 sha256，用于校验传输完整性
 * ```
 *
 * 用 zip 而不是自定义二进制：任何语言都有现成库，用户也能直接解开看。
 *
 * P1-1 协议校验（与 PC 端 `Store.importBundle` 的规则对齐）：
 * - `formatVersion`：缺省按 1；支持 1..[FORMAT_VERSION]；**大于 [FORMAT_VERSION] 拒绝读取**（包格式太新）；
 * - `schemaVersion`：对应同步实体结构版本（与 Room 数据库版本解耦，PC 端当前也是 11）；
 *   缺省按 0（老包宽容）；`schemaVersion > maxSchemaVersion` 拒绝读取（太新的包不应用，避免写坏数据）；
 * - CHECKSUM 清单里每个文件都校验 sha256；缺失 CHECKSUM 的旧包仍然接受（只校验存在的那部分）。
 *
 * **容错边界（P1-1 约定，与 `SyncEngine` 对齐）**：
 * - **解析 / 完整性错误 → 整包拒绝**：`formatVersion`/`schemaVersion` 不兼容、manifest 非法、
 *   CHECKSUM 校验失败、`ops/<origin>.jsonl` 里出现坏 op 行（JSON 非法 / 缺必需字段 / `v<1` 等），
 *   [read] 一律抛异常、**不返回任何 op**。调用方必须整包丢弃、不应用、记录 `rejected:<原因>`、不再重试；
 *   理由：CHECKSUM 已覆盖整包完整性，"校验通过却含坏行"= 生产端 bug，跳过单条会静默丢数据。
 * - **语义 / 应用层失败 → 逐 op 容错**：包解析成功后，单条 op 落库失败（如约束异常）由
 *   `SyncEngine`/`SyncMerger` 捕获、记失败次数并在达到上限后隔离，继续处理同包其余 op。
 */
object Bundle {

    const val FORMAT = "quipo.sync.bundle"
    const val FORMAT_VERSION = 1

    /**
     * 本实现理解的同步实体 schema 版本。
     *
     * 与 Room 数据库版本解耦（数据库当前 v14，但同步实体结构自 v11 起兼容，新增的本地表不进同步）；
     * PC 端 `LOCAL_SCHEMA_VERSION` 同为 11。只有同步实体结构发生不兼容变化才递增。
     */
    const val SCHEMA_VERSION = 11

    const val MANIFEST = "manifest.json"
    const val CHECKSUM = "CHECKSUM"

    data class Manifest(
        val formatVersion: Int = FORMAT_VERSION,
        val schemaVersion: Int,
        val appVersion: String,
        val deviceId: String,
        val deviceName: String,
        val platform: String,
        val createdAt: Long,
        /**
         * 每个来源设备这次带来的日志里最大的 HLC（`origin -> hlc`）。
         *
         * 与 PC 端语义对齐（PC 写 `origin -> maxHlc`；老版本 Android 曾写日志条数，读取时字符串化兼容）。
         */
        val cursors: Map<String, String>,
        val opsCount: Int
    ) {
        fun toJson(): String = Json.write(
            linkedMapOf(
                "format" to FORMAT,
                "formatVersion" to formatVersion,
                "schemaVersion" to schemaVersion,
                "appVersion" to appVersion,
                "producer" to linkedMapOf(
                    "deviceId" to deviceId,
                    "deviceName" to deviceName,
                    "platform" to platform
                ),
                "createdAt" to createdAt,
                "baseCursor" to cursors,
                "opsCount" to opsCount
            )
        )

        companion object {
            fun fromJson(text: String): Manifest {
                val map = Json.parseObject(text)
                val format = map["format"] as? String
                require(format == FORMAT) { "不是同步包：${format ?: "<缺少 format>"}" }
                val producer = map["producer"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
                val cursorMap = map["baseCursor"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
                return Manifest(
                    // 缺省/旧字段宽容：没写 formatVersion 当作 1，没写 schemaVersion 当作 0
                    formatVersion = (map["formatVersion"] as? Long)?.toInt() ?: FORMAT_VERSION,
                    schemaVersion = (map["schemaVersion"] as? Long)?.toInt() ?: 0,
                    appVersion = map["appVersion"] as? String ?: "",
                    deviceId = producer["deviceId"] as? String ?: "",
                    deviceName = producer["deviceName"] as? String ?: "",
                    platform = producer["platform"] as? String ?: "",
                    createdAt = (map["createdAt"] as? Long) ?: 0L,
                    // 老 Android 写的是数字（日志条数），PC 写的是 HLC 字符串；统一按字符串读，不因类型丢水位
                    cursors = cursorMap.mapNotNull { (k, v) -> v?.let { k.toString() to it.toString() } }.toMap(),
                    opsCount = (map["opsCount"] as? Long)?.toInt() ?: 0
                )
            }
        }
    }

    /** 读取出来的包内容；[localSections] 是本机局部段（`local/...`，只有同机恢复才使用）。 */
    data class Content(
        val manifest: Manifest,
        val ops: List<SyncOp>,
        val localSections: Map<String, String> = emptyMap()
    )

    /**
     * 写一个包。
     *
     * @param opsByDevice 设备号 -> 该设备的 JSONL 原文（要保持原样转发，不重新序列化）
     */
    fun write(
        target: File,
        manifest: Manifest,
        opsByDevice: Map<String, String>,
        localSections: Map<String, String> = emptyMap()
    ) {
        target.parentFile?.mkdirs()
        val checksums = LinkedHashMap<String, String>()
        checksums[MANIFEST] = sha256(manifest.toJson())
        opsByDevice.keys.sorted().forEach { device ->
            checksums["ops/$device.jsonl"] = sha256(opsByDevice[device].orEmpty())
        }
        localSections.keys.sorted().forEach { path ->
            checksums[path] = sha256(localSections[path].orEmpty())
        }

        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            putEntry(zip, MANIFEST, manifest.toJson())
            opsByDevice.keys.sorted().forEach { device ->
                putEntry(zip, "ops/$device.jsonl", opsByDevice[device].orEmpty())
            }
            localSections.keys.sorted().forEach { path ->
                putEntry(zip, path, localSections[path].orEmpty())
            }
            val checksumText = checksums.entries.joinToString("\n") { "${it.value}  ${it.key}" } + "\n"
            putEntry(zip, CHECKSUM, checksumText)
        }
    }

    /**
     * 读一个包，逐条校验内容哈希，并校验协议版本。
     *
     * 解析 / 完整性错误一律**整包拒绝**（抛 [IllegalArgumentException]，message 以「同步包整包拒绝：」开头）：
     * 不会返回部分 op；调用方（`SyncEngine`）据此记录 `rejected:` 并整包跳过，不应用、不重试。
     * 语义/应用层失败的逐 op 容错在 `SyncEngine`/`SyncMerger` 里，不在这里。
     *
     * @param maxSchemaVersion 本机能理解的同步实体 schema 上限；大于它的包视为「太新」直接拒绝。
     * @throws IllegalArgumentException 版本不兼容 / 校验失败 / 清单或 ops 损坏（整包拒绝）
     */
    fun read(file: File, maxSchemaVersion: Int = SCHEMA_VERSION): Content {
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(file.inputStream().buffered()).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        val manifestText = entries[MANIFEST]
            ?: throw IllegalArgumentException("同步包整包拒绝：包内缺少 $MANIFEST")
        val manifest = try {
            Manifest.fromJson(manifestText)
        } catch (e: Exception) {
            throw IllegalArgumentException("同步包整包拒绝：$MANIFEST 解析失败（${e.message}）", e)
        }

        // P1-1 协议版本校验：不兼容的包明确拒绝（调用方负责记录并跳过，不应用、不崩）
        require(manifest.formatVersion in 1..FORMAT_VERSION) {
            "同步包整包拒绝：不兼容的包格式版本 formatVersion=${manifest.formatVersion}（本机支持 1..$FORMAT_VERSION）"
        }
        require(manifest.schemaVersion <= maxSchemaVersion) {
            "同步包整包拒绝：包 schemaVersion=${manifest.schemaVersion} 比本机支持的 $maxSchemaVersion 新，拒绝应用"
        }

        entries[CHECKSUM]?.lineSequence()?.forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            require(parts.size == 2) { "同步包整包拒绝：CHECKSUM 行格式错误：$trimmed" }
            val (hash, path) = parts
            val actual = entries[path]
            require(actual != null) { "同步包整包拒绝：校验清单里有 $path，但包里没有" }
            require(sha256(actual) == hash) { "同步包整包拒绝：$path 校验失败，文件可能损坏" }
        }

        val ops = ArrayList<SyncOp>()
        entries.keys.filter { it.startsWith("ops/") && it.endsWith(".jsonl") }.sorted().forEach { path ->
            entries[path]!!.lineSequence().forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@forEachIndexed
                // 坏 op 行 = 生产端 bug（CHECKSUM 已保证内容完整）→ 整包拒绝，不能跳过单条静默丢数据
                val op = try {
                    SyncOp.fromJson(trimmed)
                } catch (e: Exception) {
                    throw IllegalArgumentException(
                        "同步包整包拒绝：$path 第 ${index + 1} 行不是合法 op（${e.message}）", e
                    )
                }
                ops += op
            }
        }
        val localSections = entries.filterKeys { it.startsWith("local/") }
        return Content(manifest, ops, localSections)
    }

    private fun putEntry(zip: ZipOutputStream, name: String, text: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    fun sha256(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
