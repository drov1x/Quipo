package app.quipo.desktop

import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * Windows 开机自启（HKCU Run 注册表）封装。
 *
 * 仅用于打包后的正式版本：开发模式下取不到可执行文件路径，[isSupported] 返回 false。
 * 所有注册表操作都通过 `reg.exe` 完成，不引入 JNA 等额外依赖。
 */
object Autostart {
    /** 注册表中的值名。 */
    const val VALUE_NAME = "Quipo"

    /** 当前用户的开机启动项注册表键。 */
    const val RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"

    /** 测试注入：完整命令行，优先级最高。 */
    private const val PROP_TEST_COMMAND = "sm.autostart.command"

    /** jpackage 打包后由启动器写入的 exe 路径。 */
    private const val PROP_JPACKAGE_APP_PATH = "jpackage.app-path"

    /** reg.exe 等待超时（毫秒换算成秒）。 */
    private const val TIMEOUT_SECONDS = 5L

    /** 是否运行在 Windows 上。 */
    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    /** 给可执行文件路径加双引号，并按 Windows 习惯简单转义内部引号。 */
    private fun quote(path: String): String =
        "\"" + path.replace("\"", "\\\"") + "\""

    /**
     * 当前 exe 应写入的完整命令行；开发模式返回 null。
     *
     * 解析优先级：
     * 1. `-Dsm.autostart.command`（测试注入，原样使用）；
     * 2. `jpackage.app-path` → `"<exe>" --background`；
     * 3. 都取不到 → null（开发模式）。
     */
    fun currentCommand(): String? {
        val injected = System.getProperty(PROP_TEST_COMMAND)?.trim()
        if (!injected.isNullOrEmpty()) return injected

        if (!isWindows()) return null
        val appPath = System.getProperty(PROP_JPACKAGE_APP_PATH)?.trim()
        if (!appPath.isNullOrEmpty()) return quote(appPath) + " --background"

        // 注意：不退回 java.class.path，那在开发模式下没有意义。
        return null
    }

    /** 是否支持/允许写入：Windows 且能解析出 exe（打包版或测试注入）。 */
    fun isSupported(): Boolean = isWindows() && currentCommand() != null

    /** reg.exe 的一次执行结果。 */
    private data class RegResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean,
    )

    /**
     * 执行 reg.exe，合并 stdout/stderr 并读取，避免管道写满导致阻塞；
     * 超时（5 秒）后强制销毁进程。
     */
    private fun runReg(vararg args: String): RegResult {
        val process = try {
            ProcessBuilder(listOf("reg.exe") + args.toList())
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            return RegResult(-1, e.message.orEmpty(), false)
        }

        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader(Charset.defaultCharset()).use { input ->
                    output.append(input.readText())
                }
            } catch (_: Exception) {
                // 进程被销毁时读取可能中断，忽略即可。
            }
        }
        reader.isDaemon = true
        reader.start()

        val finished = try {
            process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!finished) {
            process.destroyForcibly()
            try {
                process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        reader.join(1000)

        return RegResult(
            exitCode = if (finished) process.exitValue() else -1,
            output = output.toString(),
            timedOut = !finished,
        )
    }

    /**
     * 注册表里当前命令（reg query 解析；不存在/失败返回 null）。
     * 值存在但为空时返回空字符串。
     */
    fun registeredCommand(): String? {
        if (!isWindows()) return null
        val result = runReg("query", RUN_KEY, "/v", VALUE_NAME)
        if (result.timedOut || result.exitCode != 0) return null
        return parseRegQueryOutput(result.output)
    }

    /**
     * 从 `reg query` 输出中解析 REG_SZ 的值。
     *
     * 输出形如（列之间是空白，值本身可能带引号和空格）：
     * ```
     * HKEY_CURRENT_USER\...\Run
     *     Quipo    REG_SZ    "C:\...\Quipo.exe" --background
     * ```
     * 不同语言的系统提示文本不同，因此只依赖类型标记 `REG_SZ`（兼容 REG_EXPAND_SZ），
     * 取其后到行尾的文本并 trim。找不到则返回 null。
     */
    private fun parseRegQueryOutput(output: String): String? {
        val marker = Regex("REG_(?:EXPAND_)?SZ", RegexOption.IGNORE_CASE)
        output.lineSequence().forEach { line ->
            val match = marker.find(line) ?: return@forEach
            return line.substring(match.range.last + 1).trim()
        }
        return null
    }

    /** 注册表里有值即 true（不校验路径）。 */
    fun isEnabled(): Boolean = registeredCommand() != null

    /** 从完整命令行里取出可执行文件路径（引号优先，其次取第一个空白前的部分）。 */
    private fun extractExecutable(command: String): String? {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("\"")) {
            val end = trimmed.indexOf('"', 1)
            if (end <= 1) return null
            return trimmed.substring(1, end)
        }
        // 未加引号时只能尽力而为：取第一个空白前的部分。
        return trimmed.substringBefore(' ').takeIf { it.isNotEmpty() }
    }

    /** 规范化路径：统一反斜杠、去掉末尾分隔符，便于比较。 */
    private fun normalizePath(path: String): String =
        path.trim().replace('/', '\\').trimEnd('\\')

    /**
     * 注册表值存在且指向当前 exe 的命令。
     * 路径/参数不完全一致时至少比较可执行文件路径（大小写不敏感）。
     * 测试注入的完整命令行则直接整体比较。
     */
    fun registeredMatchesCurrent(): Boolean {
        val registered = registeredCommand() ?: return false
        val current = currentCommand() ?: return false

        if (!System.getProperty(PROP_TEST_COMMAND).isNullOrBlank()) {
            return registered.trim() == current.trim()
        }

        val registeredExe = extractExecutable(registered) ?: return false
        val currentExe = extractExecutable(current) ?: return false
        return normalizePath(registeredExe).equals(normalizePath(currentExe), ignoreCase = true)
    }

    /**
     * 开启/关闭开机自启。
     *
     * 开启时重新写入当前命令；关闭时删除注册表值（值不存在视为成功）。
     * 失败时返回带中文原因的 [Result.failure]。
     */
    fun setEnabled(enabled: Boolean): Result<Unit> {
        if (!isWindows()) return Result.failure(IllegalStateException("仅 Windows 支持开机自启"))

        if (enabled) {
            if (!isSupported()) return Result.failure(IllegalStateException("仅打包版支持开机自启"))
            val command = currentCommand()
                ?: return Result.failure(IllegalStateException("仅打包版支持开机自启"))

            // 必须用参数数组传递，/d 后的完整命令行作为一个参数交给 reg.exe。
            val result = runReg("add", RUN_KEY, "/v", VALUE_NAME, "/t", "REG_SZ", "/d", command, "/f")
            if (result.timedOut) return Result.failure(IllegalStateException("写入开机自启注册表超时"))
            if (result.exitCode != 0) {
                val detail = result.output.trim().take(300)
                return Result.failure(
                    IllegalStateException("写入开机自启注册表失败（退出码 ${result.exitCode}）：$detail"),
                )
            }
            return Result.success(Unit)
        }

        // 关闭：值本来就不存在时直接成功。
        if (!isEnabled()) return Result.success(Unit)

        val result = runReg("delete", RUN_KEY, "/v", VALUE_NAME, "/f")
        if (result.timedOut) return Result.failure(IllegalStateException("删除开机自启注册表超时"))
        if (result.exitCode != 0) {
            // 并发删除或“找不到”等情况：再次确认值确实不存在则视为成功。
            if (!isEnabled()) return Result.success(Unit)
            val detail = result.output.trim().take(300)
            return Result.failure(
                IllegalStateException("删除开机自启注册表失败（退出码 ${result.exitCode}）：$detail"),
            )
        }
        return Result.success(Unit)
    }

    /**
     * 若已启用但命令过期（例如便携目录移动），用当前命令重写。
     * @return 是否发生了修复。
     */
    fun repairIfNeeded(): Result<Boolean> {
        if (!isSupported()) return Result.success(false)
        if (!isEnabled()) return Result.success(false)
        if (registeredMatchesCurrent()) return Result.success(false)
        return setEnabled(true).map { true }
    }
}
