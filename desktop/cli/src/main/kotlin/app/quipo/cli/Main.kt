package app.quipo.cli

import app.quipo.sync.Bundle
import app.quipo.sync.Hlc
import app.quipo.sync.Json
import app.quipo.sync.MemorySyncStore
import app.quipo.sync.SyncMerger
import app.quipo.sync.SyncOp
import app.quipo.sync.engine.SharedDirSync
import app.quipo.sync.engine.SyncManager
import app.quipo.sync.engine.SyncScopes
import app.quipo.core.Merger
import app.quipo.core.Store
import java.io.File
import java.io.PrintStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val USAGE = """
Quipo CLI (quipo) 0.1

用法:
  quipo init                  初始化数据目录与数据库
  quipo vectors [dir]         跑 HLC / 合并测试向量
  quipo inspect <bundle.zip>  查看 bundle 的 manifest 与 op 统计
  quipo import <bundle.zip>   导入并合并到本地仓库
  quipo ls [--all] [--json]   列出任务
  quipo show <type:id>        查看一条实体
  quipo export --out <file>   导出全量 op 为 bundle
  quipo sync --folder <dir>   扫描共享目录：导入别人的包，并写出自己的全量包
  quipo sync-lan [--port N]   与已配对设备做一次局域网同步（默认端口 45872）
  quipo pair <ip:端口> <6位配对码> [--port N]  按地址配对并同步一次
  quipo sync-status [--port N] [--timeout ms] 查看同步状态、mDNS 广播、附近设备与已配对设备
  quipo serve [--port N]      常驻运行局域网服务 + mDNS + 自动同步（Ctrl+C 退出，便于 CLI 节点/联调）
  quipo rescue --out <file> <bundle...>  用一组 bundle 重建并导出（只读救援）
  quipo rebuild               丢弃投影、按 op 重放
  quipo doctor [--json]       仓库统计
  quipo devices               已见设备

通用参数:
  --data-dir <dir>         数据目录（默认 %LOCALAPPDATA%\Quipo）
  --port <n>               局域网端口（CLI 默认 45872，避开桌面端的 45871）
"""

fun main(args: Array<String>) {
    // Windows 控制台默认可能是 GBK；统一按 UTF-8 输出中文
    runCatching {
        System.setOut(PrintStream(System.out, true, "UTF-8"))
        System.setErr(PrintStream(System.err, true, "UTF-8"))
    }
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) {
        println(USAGE.trim())
        return
    }
    val dataDir = File(option(args.toList(), "--data-dir") ?: defaultDataDir())
    val cliPort = option(args.toList(), "--port")?.toIntOrNull()?.also {
        require(it in 1..65535) { "--port 必须在 1..65535" }
    } ?: 45872
    val timeoutMs = option(args.toList(), "--timeout")?.toLongOrNull()?.coerceIn(200L, 60_000L) ?: 3_000L
    val rest = stripOptions(args.toList(), setOf("--data-dir", "--port", "--timeout")).toTypedArray()
    val cmd = rest[0]
    val cmdArgs = rest.drop(1)

    try {
        when (cmd) {
            "init" -> {
                Store(dataDir.resolve("schedule.db")).use { store ->
                    println("数据目录: ${dataDir.absolutePath}")
                    println("设备号: ${store.deviceId()}")
                }
            }

            "vectors" -> {
                val dir = File(cmdArgs.firstOrNull() ?: "vectors")
                val ok = runVectors(dir)
                if (!ok) kotlin.system.exitProcess(1)
            }

            "inspect" -> {
                val file = File(cmdArgs.firstOrNull() ?: error("缺少 bundle 路径"))
                inspect(file)
            }

            "import" -> {
                val file = File(cmdArgs.firstOrNull() ?: error("缺少 bundle 路径"))
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val r = store.importBundle(file)
                    println(
                        "导入 ${file.name}: ops=${r.ops} 新增=${r.recorded} " +
                            "应用=${r.applied} 重复=${r.skippedDuplicate} " +
                            "schema=${r.schemaVersion} 校验=${if (r.checksumVerified) "OK" else "无 CHECKSUM"}"
                    )
                }
            }

            "ls" -> {
                val all = cmdArgs.contains("--all")
                val json = cmdArgs.contains("--json")
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val tasks = if (all) store.entities("task") else store.tasks()
                    if (json) {
                        tasks.forEach { println(taskJson(it)) }
                    } else {
                        if (tasks.isEmpty()) {
                            println("(没有任务)")
                        } else {
                            tasks.forEach { t ->
                                val done = if ((t.data["done"] as? Number)?.toInt() == 1) "[x]" else "[ ]"
                                val due = formatTime((t.data["dueAt"] as? Number)?.toLong())
                                val title = t.data["title"] ?: "(无标题)"
                                println("$done ${due.padEnd(16)} $title  ${t.id.take(8)}")
                            }
                            println("共 ${tasks.size} 条")
                        }
                    }
                }
            }

            "show" -> {
                val key = cmdArgs.firstOrNull() ?: error("缺少 type:id")
                val idx = key.indexOf(':')
                val type = if (idx > 0) key.substring(0, idx) else "task"
                val id = if (idx > 0) key.substring(idx + 1) else key
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val entity = store.entity(type, id)
                        ?: store.tombstone(type, id)
                    if (entity == null) {
                        println("找不到 $type:$id")
                        kotlin.system.exitProcess(2)
                    }
                    println(
                        Json.write(
                            linkedMapOf(
                                "type" to entity.type,
                                "id" to entity.id,
                                "hlc" to entity.hlc,
                                "origin" to entity.origin,
                                "deleted" to entity.deleted,
                                "data" to entity.data,
                                "fieldHlc" to entity.fieldHlc
                            )
                        )
                    )
                }
            }

            "export" -> {
                val out = option(cmdArgs.toList(), "--out") ?: "export-${System.currentTimeMillis()}.zip"
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val target = File(out)
                    store.exportBundle(target)
                    println("已导出 ${target.absolutePath}")
                }
            }

            "sync" -> {
                val folder = option(cmdArgs.toList(), "--folder")
                    ?: error("缺少 --folder <dir>")
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val sync = SharedDirSync(store.syncEngine, store.syncBackend) { SyncScopes.ALL }
                    val r = sync.sync(File(folder))
                    println(r.message)
                    println("完成：发送=${r.sentOps} 中继=${r.relayed} 收到=${r.received} 应用=${r.applied} 包=${r.bundles} 拒绝=${r.rejected}")
                }
            }

            "pair" -> {
                val address = cmdArgs.getOrNull(0) ?: error("用法: quipo pair <ip:端口> <6位配对码>")
                val code = cmdArgs.getOrNull(1) ?: error("缺少 6 位配对码")
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val manager = SyncManager(store.syncBackend, store.syncEngine, dataDir, lanPort = cliPort)
                    manager.setAutoSync(false)
                    manager.setEnabled(true)
                    manager.start()
                    try {
                        val r = manager.pairWith(address, code, autoSyncAfterPair = false)
                        if (!r.ok) {
                            println("配对失败：${r.message ?: r.errorCode ?: "未知错误"}")
                            kotlin.system.exitProcess(1)
                        }
                        val paired = r.peer
                        println("配对成功：${paired?.name?.ifBlank { paired.deviceId } ?: "已保存"}（${paired?.deviceId ?: r.remoteDeviceId}）@ ${paired?.address ?: address}")
                        val out = manager.syncNow()
                        println("同步：${out.message}")
                        println("完成：发送=${out.sentOps} 应用=${out.applied} 设备成功=${out.peersOk} 失败=${out.peersFailed}")
                        if (!out.ok) kotlin.system.exitProcess(1)
                    } finally {
                        manager.close()
                    }
                }
            }

            "sync-lan" -> {
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val manager = SyncManager(store.syncBackend, store.syncEngine, dataDir, lanPort = cliPort)
                    manager.setAutoSync(false)
                    manager.setEnabled(true)
                    manager.start()
                    try {
                        val st = manager.status()
                        println("本机: ${st.deviceName} (${st.deviceId}) · 局域网=${if (st.serverRunning) "运行中 :${st.port}" else "未运行"} · mDNS=${if (st.mdnsRunning) "已广播" else "未启动"}")
                        if (st.peers.isEmpty()) println("还没有已配对设备；先运行 quipo pair <地址> <配对码>")
                        val out = manager.syncNow()
                        println(out.message)
                        println("完成：发送=${out.sentOps} 应用=${out.applied} 设备成功=${out.peersOk} 失败=${out.peersFailed}")
                        if (!out.ok) kotlin.system.exitProcess(1)
                    } finally {
                        manager.close()
                    }
                }
            }

            "sync-status" -> {
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val manager = SyncManager(store.syncBackend, store.syncEngine, dataDir, lanPort = cliPort)
                    manager.start()
                    try {
                        var s = manager.status()
                        val deadline = System.currentTimeMillis() + timeoutMs
                        while (s.enabled && s.nearby.isEmpty() && System.currentTimeMillis() < deadline) {
                            Thread.sleep(150)
                            s = manager.status()
                        }
                        println("设备: ${s.deviceName} (${s.deviceId})")
                        println(
                            "同步: ${if (s.enabled) "已启用" else "已关闭（在桌面端同步设置里开启，或运行 quipo pair / quipo sync-lan）"}" +
                                " · 自动=${s.autoSync} · 局域网=${s.lanEnabled}" +
                                " · 即时=${s.instantSync}" +
                                " · 服务=${if (s.serverRunning) "运行中 :${s.port}" else "未运行"}" +
                                " · mDNS=${if (s.mdnsRunning) "已广播 dshsync-${s.deviceId}" else "未启动"}"
                        )
                        if (s.mdnsError.isNotBlank()) println("mDNS 错误: ${s.mdnsError}")
                        if (s.lastError.isNotBlank()) println("最近错误: ${s.lastError}")
                        println("共享目录: ${s.sharedDir}")
                        println("同步范围: ${s.scopes.joinToString(",")}")
                        println("本机地址: ${s.addresses.joinToString(", ").ifEmpty { "（无）" }}")
                        println("配对码: ${s.pairCode?.let { "$it（剩余 ${s.pairCodeRemainingMs / 1000}s）" } ?: "未生成"}")
                        println("已配对设备: ${if (s.peers.isEmpty()) "（无）" else s.peers.joinToString("；") { "${it.name}(${it.deviceId})@${it.address}" }}")
                        if (s.peerAddressHints.isNotEmpty()) {
                            println("地址变更提示（不会自动切换，需在桌面端确认）: " + s.peerAddressHints.joinToString("；") { "${it.name}(${it.deviceId})@${it.address}" })
                        }
                        println("附近设备: ${if (s.nearby.isEmpty()) "（无）" else s.nearby.joinToString("；") { "${it.name}(${it.deviceId})@${it.address}" }}")
                        println("最近结果: ${s.lastMessage.ifBlank { "尚未同步" }}")
                    } finally {
                        manager.close()
                    }
                }
            }

            "serve" -> {
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val manager = SyncManager(store.syncBackend, store.syncEngine, dataDir, lanPort = cliPort)
                    manager.setEnabled(true)
                    manager.setAutoSync(true)
                    manager.start()
                    val st = manager.status()
                    println(
                        "服务运行中：${st.deviceName}(${st.deviceId}) · 局域网 :${st.port} · " +
                            "mDNS=${if (st.mdnsRunning) "已广播 dshsync-${st.deviceId}" else "未启动"} · 自动同步=开"
                    )
                    println("按 Ctrl+C 或结束进程退出")
                    val hook = Thread { runCatching { manager.close() } }
                    Runtime.getRuntime().addShutdownHook(hook)
                    try {
                        while (true) Thread.sleep(1_000)
                    } finally {
                        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
                        manager.close()
                    }
                }
            }

            "rebuild" -> {
                Store(dataDir.resolve("schedule.db")).use { store ->
                    store.rebuild()
                    val c = store.counts()
                    println("重建完成: entities=${c.entities} tombstones=${c.tombstones}")
                }
            }

            "rescue" -> {
                val out = option(cmdArgs.toList(), "--out")
                    ?: error("缺少 --out <file>")
                val files = cmdArgs.filter { it.endsWith(".zip") && it != out }
                if (files.isEmpty()) error("至少给一个 bundle")
                val tmp = File.createTempFile("quipo-rescue", ".db")
                tmp.delete()
                try {
                    Store(tmp).use { store ->
                        var ops = 0
                        for (path in files) {
                            val r = store.importBundle(File(path))
                            ops += r.recorded
                            println("${File(path).name}: ops=${r.ops} 新增=${r.recorded}")
                        }
                        store.rebuild()
                        val target = File(out)
                        store.exportBundle(target)
                        val c = store.counts()
                        println("救援完成: op=$ops entities=${c.entities} → ${target.absolutePath}")
                    }
                } finally {
                    tmp.delete()
                    File(tmp.absolutePath + "-wal").delete()
                    File(tmp.absolutePath + "-shm").delete()
                }
            }

            "doctor" -> {
                Store(dataDir.resolve("schedule.db")).use { store ->
                    val c = store.counts()
                    val out = linkedMapOf<String, Any?>(
                        "dataDir" to dataDir.absolutePath,
                        "deviceId" to store.deviceId(),
                        "db" to store.dbFile.absolutePath,
                        "ops" to c.ops,
                        "entities" to c.entities,
                        "tombstones" to c.tombstones,
                        "pending" to c.pending
                    )
                    if (cmdArgs.contains("--json")) {
                        println(Json.write(out))
                    } else {
                        out.forEach { (k, v) -> println("$k: $v") }
                    }
                }
            }

            "devices" -> {
                Store(dataDir.resolve("schedule.db")).use { store ->
                    println("本机: ${store.deviceId()} (${store.deviceName()})")
                }
            }

            else -> {
                System.err.println("未知命令: $cmd")
                println(USAGE.trim())
                kotlin.system.exitProcess(1)
            }
        }
    } catch (t: Throwable) {
        System.err.println("失败: ${t.message}")
        kotlin.system.exitProcess(4)
    }
}

private fun defaultDataDir(): String {
    val local = System.getenv("LOCALAPPDATA")
    return if (local.isNullOrBlank()) {
        File(System.getProperty("user.home"), ".quipo").absolutePath
    } else {
        File(local, "Quipo").absolutePath
    }
}

private fun option(args: List<String>, name: String): String? {
    val i = args.indexOf(name)
    return if (i >= 0 && i + 1 < args.size) args[i + 1] else null
}

private fun stripOptions(args: List<String>, withValue: Set<String>): List<String> {
    val out = ArrayList<String>()
    var i = 0
    while (i < args.size) {
        if (args[i] in withValue) {
            i += 2
            continue
        }
        out += args[i]
        i++
    }
    return out
}

private fun taskJson(entity: Merger.Entity): String = Json.write(
    linkedMapOf(
        "id" to entity.id,
        "title" to entity.data["title"],
        "done" to ((entity.data["done"] as? Number)?.toInt() == 1),
        "dueAt" to (entity.data["dueAt"] as? Number)?.toLong(),
        "listUuid" to entity.data["listUuid"],
        "important" to ((entity.data["important"] as? Number)?.toInt() == 1),
        "urgent" to ((entity.data["urgent"] as? Number)?.toInt() == 1),
        "notes" to entity.data["notes"],
        "hlc" to entity.hlc,
        "origin" to entity.origin
    )
)

private val timeFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun formatTime(millis: Long?): String {
    if (millis == null) return "未安排"
    return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(timeFormat)
}

private fun inspect(file: File) {
    val content = Bundle.read(file)
    val m = content.manifest
    println("文件      ${file.absolutePath}")
    println("format    ${Bundle.FORMAT} v${m.formatVersion}")
    println("schema    ${m.schemaVersion}  (本机支持 ${Store.LOCAL_SCHEMA_VERSION})")
    println("producer  ${m.deviceName} [${m.deviceId}] ${m.platform}")
    println("createdAt ${m.createdAt}")
    println("ops       ${content.ops.size} (manifest 记录 ${m.opsCount})")
    println("checksum  OK（有 CHECKSUM 已逐项校验；严格读取）")
    println("cursors   ${m.cursors}")
    content.ops.groupBy { it.type to it.origin }.toSortedMap(
        compareBy({ it.first }, { it.second })
    ).forEach { (key, ops) ->
        println("  ${key.first.padEnd(18)} @${key.second.padEnd(10)} ${ops.size}")
    }
    if (content.ops.isNotEmpty()) {
        val first = content.ops.first()
        println("首条      ${first.type}:${first.id} ${first.hlc}")
        println("          ${Json.write(first.data).take(160)}")
    }
}

private fun runVectors(dir: File): Boolean {
    var ok = true
    val hlcFile = dir.resolve("hlc.json")
    val mergeFile = dir.resolve("merge.json")
    if (!hlcFile.exists() || !mergeFile.exists()) {
        System.err.println("向量目录不完整：$dir")
        return false
    }

    // ---- HLC ----
    val hlcJson = Json.parseObject(hlcFile.readText())
    val device = hlcJson["device"] as? String ?: "d3ab"
    val start = hlcJson["start"] as? String
    var wall = 0L
    val clock = Hlc.Clock(device, start) { wall }
    @Suppress("UNCHECKED_CAST")
    val cases = hlcJson["cases"] as? List<Map<String, Any?>> ?: emptyList()
    cases.forEachIndexed { i, case ->
        @Suppress("UNCHECKED_CAST")
        val event = case["event"] as? Map<String, Any?> ?: emptyMap()
        wall = (event["wall"] as? Number)?.toLong() ?: 0L
        val kind = event["kind"] as? String
        val actual = if (kind == "remote") {
            clock.receive(event["hlc"] as? String ?: "")
        } else {
            clock.next()
        }
        val expect = case["expect"] as? String
        if (actual != expect) {
            ok = false
            println("HLC  #${i + 1} FAIL: 期望 $expect 实际 $actual")
        }
    }
    println("HLC   ${cases.size} 个用例 ${if (ok) "全部通过" else "有失败"}")

    // ---- Merger ----
    val mergeJson = Json.parseObject(mergeFile.readText())
    @Suppress("UNCHECKED_CAST")
    val ops = (mergeJson["ops"] as? List<Map<String, Any?>> ?: emptyList()).map {
        SyncOp.fromJson(Json.write(it))
    }
    val store = MemorySyncStore()
    val merger = SyncMerger(store)
    ops.forEach { op -> merger.ingest(op) }
    @Suppress("UNCHECKED_CAST")
    val expectState = mergeJson["expect_state"] as? Map<String, Any?> ?: emptyMap()
    var mergeOk = true
    expectState.forEach { (key, expected) ->
        val actual = store.rows[key]
        if (expected == null) {
            if (actual != null) {
                mergeOk = false
                println("合并  $key FAIL: 期望删除，实际存在")
            }
        } else {
            @Suppress("UNCHECKED_CAST")
            val fields = expected as? Map<String, Any?> ?: emptyMap()
            fields.forEach { (field, value) ->
                if (actual?.data?.get(field) != value) {
                    mergeOk = false
                    println("合并  $key.$field FAIL: 期望 $value 实际 ${actual?.data?.get(field)}")
                }
            }
        }
    }
    @Suppress("UNCHECKED_CAST")
    val expectWinners = mergeJson["expect_winners"] as? Map<String, Any?> ?: emptyMap()
    expectWinners.forEach { (key, expected) ->
        val actualWinner = store.rows[key]?.hlc ?: store.tombstones[key]
        if (actualWinner != expected) {
            mergeOk = false
            println("合并  $key.winner FAIL: 期望 $expected 实际 $actualWinner")
        }
    }
    println("合并  ${ops.size} 条 op ${if (mergeOk) "全部通过" else "有失败"}")
    return ok && mergeOk
}
