package app.quipo.data

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.quipo.domain.WhiteNoiseCatalog
import app.quipo.domain.WhiteNoiseScene
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * 白噪音播放控制。
 *
 * 每个场景一个独立的 ExoPlayer，所以可以**同时播放多个场景**（混音），
 * 每个场景有自己的音量和进度。加场景不需要改这里，扫描目录即可。
 */
class WhiteNoiseController(private val context: Context) {

    /** 播放模式：顺序循环 / 随机 / 单曲循环。 */
    enum class PlayMode(val label: String) {
        SEQUENCE("顺序"), SHUFFLE("随机"), REPEAT_ONE("单曲")
    }

    data class SceneState(
        val playing: Boolean = false,
        /** 本轮曾播放、现在停在暂停位置（保留曲目与进度）；只用于状态展示，不持久化。 */
        val paused: Boolean = false,
        val trackIndex: Int = 0,
        val volume: Float = 0.7f,
        val title: String = "",
        val trackCount: Int = 0,
        val mode: PlayMode = PlayMode.SHUFFLE
    )

    private val _scenes = MutableStateFlow<List<WhiteNoiseScene>>(emptyList())
    val scenes: StateFlow<List<WhiteNoiseScene>> = _scenes

    private val _states = MutableStateFlow<Map<String, SceneState>>(emptyMap())
    val states: StateFlow<Map<String, SceneState>> = _states

    /** 场景播放错误（场景 id → 中文提示）；成功播放/切轨后清除。 */
    private val _errors = MutableStateFlow<Map<String, String>>(emptyMap())
    val errors: StateFlow<Map<String, String>> = _errors

    /** 音量/模式/曲目偏好；只恢复选择，不恢复播放（重启后不自动播放）。 */
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val players = mutableMapOf<String, ExoPlayer>()

    /** ExoPlayer 只能在创建它的线程（主线程）访问。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 重新扫描目录并更新场景/状态。
     *
     * 只做状态加载/播放器状态调整，**不做迁移**：迁移在启动时由 ScheduleApp 放到
     * IO 线程执行（资源接口线程也会先迁移），迁移失败/未完成时这里仍按 legacy 合并加载。
     */
    fun refresh() {
        val loaded = WhiteNoiseCatalog.load(context)
        _scenes.value = loaded
        _states.value = loaded.associate { scene ->
            val previous = _states.value[scene.id]
            val base = previous ?: persistedState(scene.id) ?: SceneState()
            val index = base.trackIndex
                .coerceIn(0, (scene.tracks.size - 1).coerceAtLeast(0))
            scene.id to base.copy(
                trackCount = scene.tracks.size,
                trackIndex = index,
                title = scene.tracks.getOrNull(index)?.let { nameOf(it) } ?: ""
            )
        }
    }

    /**
     * 资源接口改/删了文件之后由主线程调用：
     * - [affectsPlayback] 为 true：先停掉并释放受影响场景的播放器（文件可能已被删除/覆盖），
     *   再 refresh 重载；[scene] 为 null 表示不确定影响范围，全部释放；
     * - 仅封面变化：不打断播放，只 refresh。
     *
     * 不在主线程时投递到主线程执行，避免 ExoPlayer 跨线程访问。
     */
    fun onExternalResourceChanged(scene: String?, affectsPlayback: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onExternalResourceChanged(scene, affectsPlayback) }
            return
        }
        if (affectsPlayback) {
            if (scene == null) releaseAllPlayers() else releasePlayer(scene)
        }
        refresh()
    }

    /** 停止并释放一个场景的播放器（不存在时什么也不做）；状态回到未播放。 */
    private fun releasePlayer(sceneId: String) {
        val player = players.remove(sceneId) ?: return
        runCatching { player.stop() }
        runCatching { player.release() }
        update(sceneId) { it.copy(playing = false, paused = false) }
    }

    private fun releaseAllPlayers() {
        players.keys.toList().forEach { releasePlayer(it) }
    }

    fun stateOf(sceneId: String): SceneState = _states.value[sceneId] ?: SceneState()

    /** 播放/暂停；没有播放器就先建一个。 */
    fun toggle(scene: WhiteNoiseScene) {
        if (scene.tracks.isEmpty()) {
            fail(scene.id, "没有可播放的音轨")
            return
        }
        val state = stateOf(scene.id)
        if (state.playing) {
            players[scene.id]?.pause()
            update(scene.id) { it.copy(playing = false, paused = true) }
            return
        }
        val player = runCatching { ensurePlayer(scene) }.getOrElse {
            fail(scene.id, "播放失败：${it.message ?: "无法打开音频"}")
            return
        }
        player.volume = state.volume
        player.play()
        clearError(scene.id)
        update(scene.id) { it.copy(playing = true, paused = false) }
    }

    /** 下一首：同一场景内随机切到另一条（顺序随机）。 */
    fun next(scene: WhiteNoiseScene) = switchTrack(scene, forward = true)

    fun previous(scene: WhiteNoiseScene) = switchTrack(scene, forward = false)

    private fun switchTrack(scene: WhiteNoiseScene, forward: Boolean) {
        if (scene.tracks.size <= 1) {
            val player = runCatching { ensurePlayer(scene) }.getOrElse {
                fail(scene.id, "播放失败：${it.message ?: "无法打开音频"}")
                return
            }
            player.seekTo(0)
            player.play()
            clearError(scene.id)
            update(scene.id) { it.copy(playing = true, paused = false) }
            return
        }
        val current = stateOf(scene.id).trackIndex
        val candidates = scene.tracks.indices.filter { it != current }
        val index = candidates.random()
        val player = runCatching { ensurePlayer(scene) }.getOrElse {
            fail(scene.id, "播放失败：${it.message ?: "无法打开音频"}")
            return
        }
        player.seekTo(index, 0L)
        player.play()
        clearError(scene.id)
        update(scene.id) {
            it.copy(playing = true, paused = false, trackIndex = index, title = nameOf(scene.tracks[index]))
        }
    }

    /** 切换播放模式，立刻作用到播放器。 */
    fun cycleMode(scene: WhiteNoiseScene) {
        val next = when (stateOf(scene.id).mode) {
            PlayMode.SEQUENCE -> PlayMode.SHUFFLE
            PlayMode.SHUFFLE -> PlayMode.REPEAT_ONE
            PlayMode.REPEAT_ONE -> PlayMode.SEQUENCE
        }
        players[scene.id]?.let { applyMode(it, next) }
        update(scene.id) { it.copy(mode = next) }
    }

    private fun applyMode(player: ExoPlayer, mode: PlayMode) {
        when (mode) {
            PlayMode.SEQUENCE -> {
                player.shuffleModeEnabled = false
                player.repeatMode = Player.REPEAT_MODE_ALL
            }

            PlayMode.SHUFFLE -> {
                player.shuffleModeEnabled = true
                player.repeatMode = Player.REPEAT_MODE_ALL
            }

            PlayMode.REPEAT_ONE -> {
                player.shuffleModeEnabled = false
                player.repeatMode = Player.REPEAT_MODE_ONE
            }
        }
    }

    fun setVolume(sceneId: String, volume: Float) {
        val safe = volume.coerceIn(0f, 1f)
        players[sceneId]?.volume = safe
        update(sceneId) { it.copy(volume = safe) }
    }

    fun stopAll() {
        players.values.forEach { it.pause() }
        _states.value = _states.value.mapValues {
            it.value.copy(playing = false, paused = it.value.playing || it.value.paused)
        }
    }

    fun release() {
        players.values.forEach { it.release() }
        players.clear()
    }

    private fun ensurePlayer(scene: WhiteNoiseScene): ExoPlayer {
        players[scene.id]?.let { return it }
        val player = ExoPlayer.Builder(context).build().apply {
            // 本地文件必须用 file:// Uri，直接传 /data/... 路径 ExoPlayer 打不开
            setMediaItems(scene.tracks.map { MediaItem.fromUri(Uri.fromFile(java.io.File(it))) })
            val index = stateOf(scene.id).trackIndex.coerceIn(0, scene.tracks.lastIndex)
            seekTo(index, 0L)
            volume = stateOf(scene.id).volume
            applyMode(this, stateOf(scene.id).mode)
            // Media3 不会自动 prepare：不调用就一直停在 IDLE，没有任何声音
            prepare()
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    android.util.Log.i(
                        "WhiteNoise",
                        "state=$playbackState isPlaying=${isPlaying} vol=$volume dur=${duration}"
                    )
                    // 一条放完就随机换下一条，保证长时间不断
                    if (playbackState == Player.STATE_ENDED) next(scene)
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    android.util.Log.e("WhiteNoise", "player error: ${error.errorCodeName}", error)
                    // 不能留下「播放中」的幽灵：错误时立即回到未播放并给出可见提示。
                    fail(scene.id, "播放失败：文件可能损坏或格式不支持")
                }
            })
        }
        players[scene.id] = player
        return player
    }

    private fun update(sceneId: String, block: (SceneState) -> SceneState) {
        val before = _states.value[sceneId] ?: SceneState()
        val after = block(before)
        _states.value = _states.value.toMutableMap().apply {
            put(sceneId, after)
        }
        if (after.volume != before.volume || after.mode != before.mode ||
            after.trackIndex != before.trackIndex
        ) {
            persistState(sceneId, after)
        }
    }

    /** 立即清掉错误并允许重试（先释放坏掉的播放器，避免复用错误状态）。 */
    fun retry(scene: WhiteNoiseScene) {
        releasePlayer(scene.id)
        clearError(scene.id)
        toggle(scene)
    }

    fun clearError(sceneId: String) {
        if (_errors.value.containsKey(sceneId)) _errors.value = _errors.value - sceneId
    }

    private fun fail(sceneId: String, message: String) {
        update(sceneId) { it.copy(playing = false, paused = false) }
        _errors.value = _errors.value + (sceneId to message)
    }

    /** 读取某场景的持久化选择；坏数据/缺失逐项回退默认，不崩。 */
    private fun persistedState(sceneId: String): SceneState? {
        if (!prefs.contains(key(sceneId, "volume"))) return null
        val volume = prefs.getFloat(key(sceneId, "volume"), 0.7f).let {
            if (it.isFinite()) it.coerceIn(0f, 1f) else 0.7f
        }
        val mode = runCatching {
            PlayMode.valueOf(prefs.getString(key(sceneId, "mode"), null) ?: "")
        }.getOrDefault(PlayMode.SHUFFLE)
        val track = prefs.getInt(key(sceneId, "track"), 0).coerceAtLeast(0)
        return SceneState(playing = false, trackIndex = track, volume = volume, mode = mode)
    }

    internal fun persistState(sceneId: String, state: SceneState) {
        prefs.edit()
            .putFloat(key(sceneId, "volume"), state.volume)
            .putString(key(sceneId, "mode"), state.mode.name)
            .putInt(key(sceneId, "track"), state.trackIndex)
            .apply()
    }

    private fun key(sceneId: String, field: String): String = "$field:$sceneId"

    private fun nameOf(path: String): String =
        path.substringAfterLast('/').substringBeforeLast('.')

    companion object {
        private const val TAG = "WhiteNoise"
        private const val PREFS_NAME = "whitenoise_prefs"

        /**
         * 一次资源变更事件。
         *
         * @property revision 单调递增的版本号（同一进程内唯一）。
         * @property scene 变更的场景；null 表示不确定具体场景。
         * @property affectsPlayback 是否影响正在播放的内容（音轨/场景 = true，仅封面 = false）。
         */
        data class ResourceChange(
            val revision: Long,
            val scene: String?,
            val affectsPlayback: Boolean
        )

        private val eventLock = Any()
        private val revisionCounter = AtomicLong(0L)

        /**
         * 无界事件队列：不合并、不丢弃（StateFlow 会合并中间值，快速连续事件可能丢）。
         * 消费方是 ScheduleApp 的单个收集协程；无界容量保证生产方（LanSync 线程）永不阻塞。
         */
        private val _resourceChanges = Channel<ResourceChange>(Channel.UNLIMITED)

        /** 资源变更事件流；不重放历史，启动刷新不依赖它。 */
        val resourceChanges: Flow<ResourceChange> = _resourceChanges.receiveAsFlow()

        /**
         * 资源接口写/删成功后调用（任意线程安全）。
         *
         * 分配 revision 与入队在同一把锁内，保证投递顺序与 revision 顺序一致。
         * ScheduleApp 收集 [resourceChanges]，在主线程调用 [onExternalResourceChanged]。
         */
        fun notifyResourceChanged(scene: String?, affectsPlayback: Boolean = true) {
            val change: ResourceChange
            synchronized(eventLock) {
                change = ResourceChange(
                    revision = revisionCounter.incrementAndGet(),
                    scene = scene,
                    affectsPlayback = affectsPlayback
                )
                val result = _resourceChanges.trySend(change)
                if (result.isFailure) {
                    // UNLIMITED 且未关闭时不会失败；关闭（进程退出/测试清理）后只能记录。
                    Log.w(TAG, "资源变更事件入队失败: $change", result.exceptionOrNull())
                }
            }
        }

        /** 测试用：丢弃未消费事件（revision 计数器保持单调，不回退）。 */
        internal fun clearResourceChangesForTest() {
            while (_resourceChanges.tryReceive().isSuccess) {
                // drain
            }
        }
    }
}
