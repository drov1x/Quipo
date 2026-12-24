package app.quipo.desktop

import app.quipo.sync.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 白噪音播放。
 *
 * 每个场景有独立的播放线程、解码器和声卡线；多场景同时播放就是系统混音。
 * 暂停只冻结本场景的读取位置，恢复时从原位置继续，不会重新打开曲目。
 * 一个场景同一时间放一条轨道，上一首/下一首立即切轨；放完按顺序/随机/单曲模式选下一条。
 *
 * 解码走 javax.sound：wav 是 JDK 自带，mp3 靠 mp3spi，flac 靠 jflac。
 * 没有解码 SPI 的格式在电脑库中仍可管理/发送到手机，但不会冒充可播放。
 */

enum class NoiseStatus { STOPPED, PLAYING, PAUSED }

data class NoiseSceneStatus(
    val status: NoiseStatus = NoiseStatus.STOPPED,
    val trackIndex: Int = 0,
    val error: String? = null
)

internal interface NoiseDecoder : AutoCloseable {
    /** 读入交错立体声；返回帧数，0 表示曲目结束。 */
    fun read(into: FloatArray, frames: Int): Int
}

internal fun interface NoiseDecoderFactory {
    fun open(file: File): NoiseDecoder
}

internal interface NoiseOutput : AutoCloseable {
    fun write(bytes: ByteArray, length: Int)
    fun pause()
    fun resume()
}

internal fun interface NoiseOutputFactory {
    fun open(format: AudioFormat): NoiseOutput
}

private class NoiseFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 可注入解码/输出的播放核心。生产代码由 [NoiseEngine] 持有；测试用假实现验证
 * 暂停位置、切轨、模式、多实例隔离和错误状态，不依赖本机声卡。
 */
internal class NoisePlaybackEngine(
    stateFile: File? = null,
    private val decoderFactory: NoiseDecoderFactory = JavaSoundDecoderFactory,
    private val outputFactory: NoiseOutputFactory = JavaSoundOutputFactory,
    private val random: Random = Random.Default
) {
    private val lock = Any()
    private val players = linkedMapOf<String, ScenePlayback>()
    private val volumes = linkedMapOf<String, Float>()
    private val modes = linkedMapOf<String, Int>()
    private val trackIndexes = linkedMapOf<String, Int>()
    private val trackNames = linkedMapOf<String, String>()
    private val errors = linkedMapOf<String, String>()
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var stateFile: File? = stateFile

    @Volatile
    var master: Float = DEFAULT_MASTER
        private set

    init {
        load()
    }

    // ---------------- 状态 ----------------

    fun attach(dir: File) {
        stopAllAndWait()
        stateFile = File(dir, STATE_FILE_NAME)
        synchronized(lock) {
            volumes.clear()
            modes.clear()
            trackIndexes.clear()
            trackNames.clear()
            errors.clear()
            master = DEFAULT_MASTER
        }
        load()
    }

    fun addChangeListener(listener: () -> Unit): AutoCloseable {
        changeListeners += listener
        return AutoCloseable { changeListeners -= listener }
    }

    private fun notifyChanged() {
        changeListeners.forEach { runCatching(it) }
    }

    fun playingIds(): Set<String> = synchronized(lock) {
        players.filterValues { it.status == NoiseStatus.PLAYING }.keys.toSet()
    }

    fun pausedIds(): Set<String> = synchronized(lock) {
        players.filterValues { it.status == NoiseStatus.PAUSED }.keys.toSet()
    }

    fun activeIds(): Set<String> = synchronized(lock) { players.keys.toSet() }

    fun statusOf(id: String): NoiseSceneStatus = synchronized(lock) {
        val player = players[id]
        NoiseSceneStatus(
            status = player?.status ?: NoiseStatus.STOPPED,
            trackIndex = trackIndexes[id] ?: 0,
            error = errors[id]
        )
    }

    fun errorOf(id: String): String? = synchronized(lock) { errors[id] }

    fun clearError(id: String) {
        synchronized(lock) { errors.remove(id) }
        notifyChanged()
    }

    fun volumeOf(id: String): Float = synchronized(lock) { volumes[id] ?: DEFAULT_VOLUME }

    fun modeOf(id: String): Int = synchronized(lock) { modes[id] ?: DEFAULT_MODE }

    fun trackOf(id: String): Int = synchronized(lock) { trackIndexes[id] ?: 0 }

    fun setVolume(id: String, value: Float) {
        val v = value.finiteUnit()
        val player = synchronized(lock) {
            volumes[id] = v
            saveLocked()
            players[id]
        }
        player?.volume = v
    }

    fun setMasterVolume(value: Float) {
        master = value.finiteUnit()
        synchronized(lock) { saveLocked() }
    }

    fun cycleMode(id: String) {
        val player: ScenePlayback?
        val next: Int
        synchronized(lock) {
            next = ((modes[id] ?: DEFAULT_MODE) + 1) % MODE_COUNT
            modes[id] = next
            player = players[id]
            saveLocked()
        }
        player?.mode = next
    }

    // ---------------- 播放控制 ----------------

    /** 播放/暂停/继续；返回可以立即显示的中文错误，成功为 null。 */
    fun toggle(scene: NoiseScene): String? {
        val playable = scene.playableTracks
        if (playable.isEmpty()) return emptySceneMessage(scene)

        val existing = synchronized(lock) { players[scene.id] }
        if (existing != null) {
            when (existing.status) {
                NoiseStatus.PLAYING -> existing.pause()
                NoiseStatus.PAUSED -> {
                    synchronized(lock) { errors.remove(scene.id) }
                    existing.resume()
                }
                NoiseStatus.STOPPED -> Unit
            }
            notifyChanged()
            return null
        }

        synchronized(lock) {
            // 双击可能同时到达；第二次看到已存在的播放器就只做暂停。
            val raced = players[scene.id]
            if (raced != null) {
                if (raced.status == NoiseStatus.PLAYING) raced.pause() else raced.resume()
                return null
            }
            errors.remove(scene.id)
            val index = resolveTrackLocked(scene)
            players[scene.id] = ScenePlayback(
                scene = scene,
                playable = playable,
                startIndex = index,
                initialMode = modes[scene.id] ?: DEFAULT_MODE,
                initialVolume = volumes[scene.id] ?: DEFAULT_VOLUME
            )
        }
        notifyChanged()
        return null
    }

    fun pause(id: String) {
        val player = synchronized(lock) { players[id] } ?: return
        player.pause()
        notifyChanged()
    }

    fun resume(id: String) {
        val player = synchronized(lock) { players[id] } ?: return
        synchronized(lock) { errors.remove(id) }
        player.resume()
        notifyChanged()
    }

    /** 全部播放：已在播的保持，暂停的继续，未播的尝试启动；返回各场景错误。 */
    fun playAll(scenes: List<NoiseScene>): Map<String, String> {
        val failures = linkedMapOf<String, String>()
        scenes.forEach { scene ->
            if (scene.playableTracks.isEmpty()) {
                failures[scene.id] = emptySceneMessage(scene)
                synchronized(lock) { errors[scene.id] = failures.getValue(scene.id) }
                return@forEach
            }
            val existing = synchronized(lock) { players[scene.id] }
            if (existing == null) {
                toggle(scene)?.let { failures[scene.id] = it }
            } else if (existing.status == NoiseStatus.PAUSED) {
                resume(scene.id)
            }
        }
        notifyChanged()
        return failures
    }

    /** 全部暂停：保留每个场景的曲目和读取位置，不释放播放器。 */
    fun pauseAll() {
        val active = synchronized(lock) { players.values.toList() }
        active.forEach { it.pause() }
        notifyChanged()
    }

    /** 全部按钮：只要有正在播放的就全部暂停，否则全部播放/继续。 */
    fun toggleAll(scenes: List<NoiseScene>): Map<String, String> {
        val anyPlaying = synchronized(lock) { players.values.any { it.status == NoiseStatus.PLAYING } }
        if (anyPlaying) {
            pauseAll()
            return emptyMap()
        }
        return playAll(scenes)
    }

    fun next(scene: NoiseScene): String? = switchTrack(scene, forward = true)

    fun previous(scene: NoiseScene): String? = switchTrack(scene, forward = false)

    private fun switchTrack(scene: NoiseScene, forward: Boolean): String? {
        val playable = scene.playableTracks
        if (playable.isEmpty()) return emptySceneMessage(scene)
        if (playable.size <= 1) {
            val player = synchronized(lock) { players[scene.id] }
            player?.restart()
            return null
        }
        val player: ScenePlayback?
        val index: Int
        synchronized(lock) {
            val current = resolveTrackLocked(scene)
            index = if (forward) (current + 1) % playable.size
            else (current - 1 + playable.size) % playable.size
            trackIndexes[scene.id] = index
            trackNames[scene.id] = playable[index].name
            player = players[scene.id]
            saveLocked()
        }
        player?.switchTo(index)
        notifyChanged()
        return null
    }

    fun stop(id: String) {
        val player = synchronized(lock) { players.remove(id) }
        player?.stop()
        notifyChanged()
    }

    /** 停止并等待线程退出、释放文件句柄（改名/删除/覆盖音轨前必须调用）。 */
    fun stopAndWait(id: String, timeoutMs: Long = 2_000): Boolean {
        val player = synchronized(lock) { players.remove(id) }
            ?: return true
        player.stop()
        val stopped = player.awaitStopped(timeoutMs)
        notifyChanged()
        return stopped
    }

    fun stopAll() {
        val active = synchronized(lock) {
            val list = players.values.toList()
            players.clear()
            list
        }
        active.forEach { it.stop() }
        notifyChanged()
    }

    fun stopAllAndWait(timeoutMs: Long = 2_000) {
        val active = synchronized(lock) {
            val list = players.values.toList()
            players.clear()
            list
        }
        active.forEach { player ->
            player.stop()
            player.awaitStopped(timeoutMs)
        }
        notifyChanged()
    }

    // ---------------- 播放线程回调 ----------------

    private fun trackChanged(scene: NoiseScene, index: Int) {
        synchronized(lock) {
            trackIndexes[scene.id] = index
            trackNames[scene.id] = scene.playableTracks.getOrNull(index)?.name ?: ""
            saveLocked()
        }
        notifyChanged()
    }

    private fun finished(player: ScenePlayback, error: String?) {
        synchronized(lock) {
            if (players[player.sceneId] === player) players.remove(player.sceneId)
            if (error != null) errors[player.sceneId] = error else errors.remove(player.sceneId)
        }
        notifyChanged()
    }

    // ---------------- 播放器 ----------------

    private inner class ScenePlayback(
        val scene: NoiseScene,
        private val playable: List<File>,
        startIndex: Int,
        initialMode: Int,
        initialVolume: Float
    ) {
        val sceneId: String get() = scene.id

        @Volatile
        var volume: Float = initialVolume.finiteUnit()

        @Volatile
        var mode: Int = initialMode.coerceIn(0, MODE_COUNT - 1)

        @Volatile
        var status: NoiseStatus = NoiseStatus.PLAYING
            private set

        private val playerLock = java.lang.Object()
        private var paused = false
        private var stopped = false
        private var request = -1
        private var index = startIndex.coerceIn(0, playable.lastIndex)

        private val thread = Thread({ runPlayback() }, "noise-${scene.id}").apply {
            isDaemon = true
            start()
        }

        fun pause() {
            synchronized(playerLock) {
                if (stopped) return
                paused = true
                status = NoiseStatus.PAUSED
                playerLock.notifyAll()
            }
        }

        fun resume() {
            synchronized(playerLock) {
                if (stopped) return
                paused = false
                status = NoiseStatus.PLAYING
                playerLock.notifyAll()
            }
        }

        fun switchTo(newIndex: Int) {
            synchronized(playerLock) {
                request = newIndex
                playerLock.notifyAll()
            }
        }

        fun restart() {
            synchronized(playerLock) {
                request = index
                playerLock.notifyAll()
            }
        }

        fun stop() {
            synchronized(playerLock) {
                stopped = true
                paused = false
                playerLock.notifyAll()
            }
        }

        fun awaitStopped(timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (thread.isAlive && System.nanoTime() < deadline) {
                try {
                    thread.join(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return !thread.isAlive
        }

        private fun openDecoder(at: Int): NoiseDecoder {
            val file = playable.getOrNull(at)
                ?: throw NoiseFailure("曲目不存在，可能已被删除")
            return openDecoder(file)
        }

        private fun runPlayback() {
            var output: NoiseOutput? = null
            var decoder: NoiseDecoder? = null
            var outputPaused = false
            var error: String? = null
            try {
                output = outputFactory.open(FORMAT)
                decoder = try {
                    openDecoder(index)
                } catch (t: Throwable) {
                    throw NoiseFailure(humanAudioError(t), t)
                }
                val mix = FloatArray(FRAMES * CHANNELS)
                val bytes = ByteArray(FRAMES * CHANNELS * 2)
                var emptyTracks = 0

                while (true) {
                    val (req, isPaused, isStopped) = synchronized(playerLock) {
                        val r = request
                        request = -1
                        Triple(r, paused, stopped)
                    }
                    if (isStopped) break

                    if (req >= 0) {
                        decoder?.close()
                        index = req.coerceIn(0, playable.lastIndex)
                        decoder = try {
                            openDecoder(index)
                        } catch (t: Throwable) {
                            throw NoiseFailure(humanAudioError(t), t)
                        }
                        emptyTracks = 0
                        trackChanged(scene, index)
                    }

                    if (isPaused) {
                        status = NoiseStatus.PAUSED
                        if (!outputPaused) {
                            runCatching { output.pause() }
                            outputPaused = true
                        }
                        synchronized(playerLock) {
                            while (paused && !stopped && request < 0) {
                                playerLock.wait(250)
                            }
                        }
                        continue
                    }

                    status = NoiseStatus.PLAYING
                    if (outputPaused) {
                        runCatching { output.resume() }
                        outputPaused = false
                    }

                    java.util.Arrays.fill(mix, 0f)
                    val got = decoder?.read(mix, FRAMES) ?: 0
                    if (got <= 0) {
                        emptyTracks++
                        if (emptyTracks > playable.size) {
                            throw NoiseFailure("无法读取「${playable[index].name}」，文件可能已损坏")
                        }
                        decoder?.close()
                        val next = chooseNextTrack(index, playable.size, mode, random)
                        index = next
                        decoder = try {
                            openDecoder(index)
                        } catch (t: Throwable) {
                            throw NoiseFailure(humanAudioError(t), t)
                        }
                        trackChanged(scene, index)
                        continue
                    }
                    emptyTracks = 0

                    val gain = volume * master
                    var out = 0
                    for (frame in 0 until got) {
                        val left = (mix[frame * 2] * gain).coerceIn(-1f, 1f)
                        val right = (mix[frame * 2 + 1] * gain).coerceIn(-1f, 1f)
                        var v = (left * 32767f).roundToInt()
                        bytes[out++] = (v and 0xFF).toByte()
                        bytes[out++] = ((v shr 8) and 0xFF).toByte()
                        v = (right * 32767f).roundToInt()
                        bytes[out++] = (v and 0xFF).toByte()
                        bytes[out++] = ((v shr 8) and 0xFF).toByte()
                    }
                    output.write(bytes, out)
                }
            } catch (t: Throwable) {
                error = humanAudioError(t)
                println("[noise] ${scene.id} failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                status = NoiseStatus.STOPPED
                runCatching { decoder?.close() }
                runCatching { output?.close() }
                finished(this, error)
            }
        }

    }

    // ---------------- 曲目选择 ----------------

    private fun resolveTrackLocked(scene: NoiseScene): Int {
        val playable = scene.playableTracks
        if (playable.isEmpty()) return 0
        val savedName = trackNames[scene.id]
        val byName = savedName?.let { name -> playable.indexOfFirst { it.name == name } } ?: -1
        val index = if (byName >= 0) byName
        else (trackIndexes[scene.id] ?: 0).coerceIn(0, playable.lastIndex)
        trackIndexes[scene.id] = index
        trackNames[scene.id] = playable[index].name
        return index
    }

    private fun emptySceneMessage(scene: NoiseScene): String {
        if (scene.tracks.isEmpty()) return "场景里没有音频"
        val exts = scene.tracks.map { fileExtensionOf(it.name) }.filter { it.isNotEmpty() }.distinct()
        return if (exts.isEmpty()) {
            "场景里没有可播放的音频"
        } else {
            "电脑暂不支持 ${exts.joinToString("/") { ".$it" }} 解码，请转成 mp3 / wav / flac"
        }
    }

    private fun openDecoder(file: File): NoiseDecoder {
        val ext = fileExtensionOf(file.name)
        if (ext.isEmpty()) throw NoiseFailure("「${file.name}」没有扩展名，无法识别音频格式")
        if (ext !in PC_PLAYABLE_AUDIO_EXTS) {
            throw NoiseFailure("电脑暂不支持 .$ext 解码，请转成 mp3 / wav / flac")
        }
        if (!file.isFile) throw NoiseFailure("音频文件不存在：${file.name}")
        if (file.length() <= 0L) throw NoiseFailure("音频文件是空的：${file.name}")
        return try {
            decoderFactory.open(file)
        } catch (t: Throwable) {
            throw NoiseFailure("无法解码「${file.name}」：${humanAudioError(t)}", t)
        }
    }

    // ---------------- 持久化 ----------------

    private fun saveLocked() {
        val file = stateFile ?: return
        runCatching {
            val scenes = linkedMapOf<String, Any?>()
            val ids = (volumes.keys + modes.keys + trackIndexes.keys + trackNames.keys).distinct()
            ids.forEach { id ->
                scenes[id] = linkedMapOf<String, Any?>(
                    "vol" to volumeOfLocked(id).toDouble(),
                    "mode" to (modes[id] ?: DEFAULT_MODE),
                    "track" to (trackIndexes[id] ?: 0),
                    "trackName" to trackNames[id]
                )
            }
            val text = Json.write(
                linkedMapOf<String, Any?>(
                    "version" to 1,
                    "master" to master.toDouble(),
                    "scenes" to scenes
                )
            )
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, ".${file.name}.tmp")
            FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }.onFailure {
            // 偏好保存失败不能影响播放；下次修改会重试。
            println("[noise] 保存设置失败: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun volumeOfLocked(id: String): Float = (volumes[id] ?: DEFAULT_VOLUME).finiteUnit()

    private fun load() {
        val file = stateFile?.takeIf { it.isFile } ?: return
        try {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) throw IllegalArgumentException("空文件")
            val map = Json.parseObject(text)
            synchronized(lock) {
                (map["master"] as? Number)?.toFloat()?.finiteUnit()?.let { master = it }
                val scenes = map["scenes"] as? Map<*, *> ?: return@synchronized
                scenes.forEach { (key, raw) ->
                    val id = key?.toString()?.takeIf { it.isNotBlank() } ?: return@forEach
                    val entry = raw as? Map<*, *> ?: return@forEach
                    (entry["vol"] as? Number)?.toFloat()?.finiteUnit()?.let { volumes[id] = it }
                    (entry["mode"] as? Number)?.toInt()?.takeIf { it in 0 until MODE_COUNT }
                        ?.let { modes[id] = it }
                    (entry["track"] as? Number)?.toInt()?.takeIf { it >= 0 }
                        ?.let { trackIndexes[id] = it }
                    (entry["trackName"] as? String)?.takeIf { it.isNotBlank() }
                        ?.let { trackNames[id] = it }
                }
            }
        } catch (t: Throwable) {
            // 损坏/半写入/目录不可读：保留默认值，并把坏文件挪开，避免每次启动重复报错。
            println("[noise] 读取设置失败，已使用默认值: ${t.javaClass.simpleName}: ${t.message}")
            runCatching {
                val bad = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
                file.renameTo(bad)
            }
        }
    }

    internal fun prefsSnapshot(): Map<String, Any?> = synchronized(lock) {
        linkedMapOf(
            "master" to master,
            "scenes" to (volumes.keys + modes.keys + trackIndexes.keys).distinct().associateWith { id ->
                linkedMapOf(
                    "vol" to volumeOfLocked(id),
                    "mode" to (modes[id] ?: DEFAULT_MODE),
                    "track" to (trackIndexes[id] ?: 0),
                    "trackName" to trackNames[id]
                )
            }
        )
    }

    companion object {
        const val STATE_FILE_NAME = "noise-state.json"
        const val DEFAULT_VOLUME = 0.7f
        const val DEFAULT_MASTER = 0.7f
        const val DEFAULT_MODE = 1
        const val MODE_COUNT = 3
        const val RATE = 44_100
        const val CHANNELS = 2
        const val FRAMES = 2048
        val FORMAT: AudioFormat = AudioFormat(RATE.toFloat(), 16, CHANNELS, true, false)
    }
}

/** 曲目放完后的下一条：顺序循环、随机换另一条、单曲重放。 */
internal fun chooseNextTrack(current: Int, size: Int, mode: Int, random: Random = Random.Default): Int {
    if (size <= 1) return current.coerceIn(0, (size - 1).coerceAtLeast(0))
    val safeCurrent = current.coerceIn(0, size - 1)
    return when (mode) {
        2 -> safeCurrent
        1 -> (safeCurrent + 1 + random.nextInt(size - 1)) % size
        else -> (safeCurrent + 1) % size
    }
}

private fun Float.finiteUnit(): Float = if (isFinite()) coerceIn(0f, 1f) else 0f

private fun humanAudioError(t: Throwable): String {
    val message = generateSequence(t) { it.cause }.mapNotNull { it.message }.firstOrNull { !it.isNullOrBlank() }
    return when {
        t is NoiseFailure && message != null -> message
        t is javax.sound.sampled.LineUnavailableException -> "没有可用的音频输出设备，或设备被占用"
        t is javax.sound.sampled.UnsupportedAudioFileException ->
            "无法解码音频：格式不受支持或文件已损坏"
        t is java.io.FileNotFoundException -> "音频文件不存在或无法读取"
        t is java.io.IOException -> "音频读取失败：${message ?: t.javaClass.simpleName}"
        t is IllegalArgumentException && message != null -> message
        else -> "播放失败：${message ?: t.javaClass.simpleName}"
    }
}

private object JavaSoundDecoderFactory : NoiseDecoderFactory {
    override fun open(file: File): NoiseDecoder = JavaSoundDecoder(file)
}

private object JavaSoundOutputFactory : NoiseOutputFactory {
    override fun open(format: AudioFormat): NoiseOutput = JavaSoundOutput(format)
}

/** 一条音轨：转成 44.1k/16bit/立体声；读到结尾返回实际帧数，由外面决定下一条。 */
private class JavaSoundDecoder(file: File) : NoiseDecoder {
    private val stream: AudioInputStream = run {
        val raw = AudioSystem.getAudioInputStream(file)
        AudioSystem.getAudioInputStream(NoisePlaybackEngine.FORMAT, raw)
    }
    private val buf = ByteArray(16 * 1024)
    private var pos = 0
    private var len = 0

    override fun read(into: FloatArray, frames: Int): Int {
        var filled = 0
        while (filled < frames) {
            if (pos >= len) {
                val read = stream.read(buf, 0, buf.size)
                pos = 0
                len = read
                if (read <= 0) break
            }
            var take = minOf(len - pos, (frames - filled) * 4)
            take -= take % 4
            if (take <= 0) {
                pos = len
                continue
            }
            val base = filled * 2
            var k = 0
            while (k < take) {
                val lo = buf[pos + k].toInt() and 0xFF
                val hi = buf[pos + k + 1].toInt() shl 8
                into[base + k / 2] += (hi or lo).toShort().toInt() / 32768f
                k += 2
            }
            pos += take
            filled += take / 4
        }
        return filled
    }

    override fun close() {
        runCatching { stream.close() }
    }
}

private class JavaSoundOutput(format: AudioFormat) : NoiseOutput {
    private val line: SourceDataLine = run {
        val info = DataLine.Info(SourceDataLine::class.java, format)
        (AudioSystem.getLine(info) as SourceDataLine).apply {
            open(format, NoisePlaybackEngine.RATE / 2)
            start()
        }
    }

    override fun write(bytes: ByteArray, length: Int) {
        if (length > 0) line.write(bytes, 0, length)
    }

    override fun pause() {
        line.stop()
    }

    override fun resume() {
        line.start()
    }

    override fun close() {
        runCatching { line.stop() }
        runCatching { line.close() }
    }
}

/**
 * UI 使用的单例。真正的状态机在 [NoisePlaybackEngine]，这里只做转发，
 * 方便测试不碰声卡、不污染用户目录。
 */
object NoiseEngine {
    private val engine = NoisePlaybackEngine()

    val format: AudioFormat get() = NoisePlaybackEngine.FORMAT
    const val RATE = NoisePlaybackEngine.RATE

    val master: Float get() = engine.master

    fun attach(dir: File) = engine.attach(dir)
    fun addChangeListener(listener: () -> Unit): AutoCloseable = engine.addChangeListener(listener)
    fun playingIds(): Set<String> = engine.playingIds()
    fun pausedIds(): Set<String> = engine.pausedIds()
    fun activeIds(): Set<String> = engine.activeIds()
    fun statusOf(id: String): NoiseSceneStatus = engine.statusOf(id)
    fun errorOf(id: String): String? = engine.errorOf(id)
    fun clearError(id: String) = engine.clearError(id)
    fun volumeOf(id: String): Float = engine.volumeOf(id)
    fun modeOf(id: String): Int = engine.modeOf(id)
    fun trackOf(id: String): Int = engine.trackOf(id)
    fun setVolume(id: String, value: Float) = engine.setVolume(id, value)
    fun setMasterVolume(value: Float) = engine.setMasterVolume(value)
    fun cycleMode(id: String) = engine.cycleMode(id)
    fun toggle(scene: NoiseScene): String? = engine.toggle(scene)
    fun pause(id: String) = engine.pause(id)
    fun resume(id: String) = engine.resume(id)
    fun playAll(scenes: List<NoiseScene>): Map<String, String> = engine.playAll(scenes)
    fun pauseAll() = engine.pauseAll()
    fun toggleAll(scenes: List<NoiseScene>): Map<String, String> = engine.toggleAll(scenes)
    fun next(scene: NoiseScene): String? = engine.next(scene)
    fun previous(scene: NoiseScene): String? = engine.previous(scene)
    fun stop(id: String) = engine.stop(id)
    fun stopAndWait(id: String, timeoutMs: Long = 2_000): Boolean = engine.stopAndWait(id, timeoutMs)
    fun stopAll() = engine.stopAll()
    fun stopAllAndWait(timeoutMs: Long = 2_000) = engine.stopAllAndWait(timeoutMs)
}
