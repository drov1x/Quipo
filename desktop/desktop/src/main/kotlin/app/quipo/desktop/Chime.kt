package app.quipo.desktop

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 阶段结束的提示音：直接合成一段钟声，不依赖素材文件。
 * 专注结束是 880+1320Hz 的双音，休息结束是 660Hz 单音，都是指数衰减。
 */
object Chime {

    @Volatile
    var enabled = true

    @Volatile
    private var reminderThread: Thread? = null

    fun phaseDone(longBreakNext: Boolean) = play(if (longBreakNext) 0 else 1)

    /** 提醒提示音/闹铃：普通提醒短促重复约 8 秒；闹铃更急、按响铃时长循环，直到 stopReminder 或自然结束。 */
    @Synchronized
    fun reminder(alarm: Boolean, seconds: Int) {
        if (!enabled) return
        stopReminder()
        val totalMs = seconds.coerceIn(1, 300) * 1000L
        val thread = Thread({
            val end = System.currentTimeMillis() + totalMs
            while (!Thread.currentThread().isInterrupted && System.currentTimeMillis() < end) {
                runCatching { playTone(if (alarm) 0 else 1) }
                val remain = end - System.currentTimeMillis()
                if (remain <= 0) break
                try {
                    Thread.sleep(minOf(remain, if (alarm) 250L else 650L))
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "reminder-chime").apply { isDaemon = true }
        reminderThread = thread
        thread.start()
    }

    @Synchronized
    fun stopReminder() {
        reminderThread?.interrupt()
        reminderThread = null
    }

    private fun play(kind: Int) {
        if (!enabled) return
        val thread = Thread({ runCatching { playTone(kind) } }, "chime").apply { isDaemon = true }
        thread.start()
    }

    private fun playTone(kind: Int) {
        val rate = 44100
        val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
        val seconds = if (kind == 1) 0.7 else 1.25
        val count = (rate * seconds).toInt()
        val data = ByteArray(count * 2)
        for (i in 0 until count) {
            val t = i.toDouble() / rate
            val env = exp(-3.0 * t)
            val s = if (kind == 1) {
                sin(2 * PI * 660 * t)
            } else {
                sin(2 * PI * 880 * t) * 0.62 + sin(2 * PI * 1320 * t) * 0.38
            }
            val v = (s * env * 0.32 * 32767).toInt().coerceIn(-32768, 32767)
            data[i * 2] = (v and 0xFF).toByte()
            data[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val info = DataLine.Info(SourceDataLine::class.java, format)
        val line = AudioSystem.getLine(info) as SourceDataLine
        line.open(format)
        line.start()
        line.write(data, 0, data.size)
        line.drain()
        line.stop()
        line.close()
    }
}
