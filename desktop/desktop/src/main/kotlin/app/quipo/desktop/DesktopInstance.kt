package app.quipo.desktop

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Windows 桌面端单实例控制。
 *
 * 不使用同步服务的端口，而是在数据目录里放一把文件锁，并让主实例监听一个随机的
 * 回环端口。第二个实例通过端口文件找到主实例，发送 ACTIVATE 或 PING。
 */
class DesktopInstance private constructor(
    private val portFile: File,
    private val server: ServerSocket,
    private val channel: FileChannel,
    private val lock: FileLock,
    private val port: Int
) : Closeable {

    sealed interface AcquireResult {
        data class Primary(val instance: DesktopInstance, val port: Int) : AcquireResult
        data class AlreadyRunning(val activated: Boolean) : AcquireResult
    }

    private val closed = AtomicBoolean(false)
    private val activateHandler = AtomicReference<(() -> Unit)?>(null)

    @Volatile
    private var listenerThread: Thread? = null

    /** 主实例收到第二实例 ACTIVATE 时回调（后台线程调用）。可多次注册/覆盖，线程安全。 */
    fun onActivate(handler: () -> Unit) {
        activateHandler.set(handler)
    }

    override fun close() {
        // 幂等：重复调用直接返回。
        if (!closed.compareAndSet(false, true)) return

        try {
            server.close()
        } catch (_: IOException) {
        }
        listenerThread?.interrupt()

        // 在释放锁之前删端口文件：新主实例拿到锁后会立刻写自己的端口，
        // 先删可以避免和它竞争同一个文件。
        deletePortFileIfOwned()

        try {
            lock.release()
        } catch (_: Exception) {
        }
        try {
            channel.close()
        } catch (_: IOException) {
        }
    }

    private fun publishPort() {
        val temp = File(portFile.parentFile, portFile.name + ".tmp")
        try {
            temp.writeText("$port\n")
            try {
                Files.move(
                    temp.toPath(),
                    portFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), portFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                // 某些 Windows 文件系统不支持原子替换，退化成普通覆盖。
                Files.move(temp.toPath(), portFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: IOException) {
            // 原子写入整体失败时，至少尝试直接覆盖。
            portFile.writeText("$port\n")
        } finally {
            temp.delete()
        }
    }

    private fun startListener() {
        val thread = Thread({ listenLoop() }, "desktop-instance-listener")
        thread.isDaemon = true
        listenerThread = thread
        thread.start()
    }

    private fun listenLoop() {
        while (!closed.get()) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                if (closed.get() || server.isClosed) return
                continue
            }
            handleConnection(socket)
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_READ_TIMEOUT_MS
            val command = readLineLimited(
                InputStreamReader(socket.getInputStream(), Charsets.UTF_8),
                MAX_COMMAND_LENGTH
            )?.trim() ?: return

            when (command) {
                "ACTIVATE" -> {
                    val handler = activateHandler.get()
                    if (handler != null) {
                        // 回调是外部代码，异常不能影响监听线程。
                        try {
                            handler()
                        } catch (_: Exception) {
                        }
                    }
                }
                "PING" -> Unit
                else -> return
            }

            val output = socket.getOutputStream()
            output.write("OK\n".toByteArray(Charsets.UTF_8))
            output.flush()
        } catch (_: IOException) {
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun deletePortFileIfOwned() {
        try {
            if (!portFile.isFile) return
            val writtenPort = portFile.readText().trim().toIntOrNull()
            if (writtenPort == port) {
                portFile.delete()
            }
        } catch (_: IOException) {
        }
    }

    private class LockHandle(val channel: FileChannel, val lock: FileLock)

    companion object {
        private const val LOCK_FILE_NAME = "desktop-instance.lock"
        private const val PORT_FILE_NAME = "desktop-instance.port"
        private const val CONNECT_TIMEOUT_MS = 250
        private const val READ_TIMEOUT_MS = 1_500
        private const val SOCKET_READ_TIMEOUT_MS = 1_000
        private const val RETRY_DELAY_MS = 150L
        private const val MAX_CONNECT_ATTEMPTS = 15
        private const val MAX_COMMAND_LENGTH = 32

        /**
         * 在创建 Store 之前调用。
         *
         * 拿到锁就是主实例；否则尝试唤醒已有实例。这里不会调用 exitProcess，
         * 是否退出由调用方根据返回值决定。
         */
        fun acquire(
            dataDir: File,
            requestActivation: Boolean = true,
            timeoutMs: Long = 3_000
        ): AcquireResult {
            val directory = dataDir.absoluteFile
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                return AcquireResult.AlreadyRunning(false)
            }

            val lockFile = File(directory, LOCK_FILE_NAME)
            val portFile = File(directory, PORT_FILE_NAME)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))

            // 1. 先抢锁。拿到锁的一定是主实例。
            val firstLock = tryAcquireLock(lockFile)
            if (firstLock != null) {
                val primary = startPrimary(portFile, firstLock)
                return primary ?: AcquireResult.AlreadyRunning(false)
            }

            // 2. 没拿到锁：说明已有实例，读端口并重试连接。
            //    覆盖“旧实例正在退出 / 新实例刚拿到锁还没写端口”的短暂窗口。
            var attempts = 0
            while (attempts < MAX_CONNECT_ATTEMPTS) {
                val remaining = remainingMs(deadline)
                if (remaining <= 0L) break

                val port = readPort(portFile)
                if (port != null) {
                    val readTimeout = minOf(READ_TIMEOUT_MS.toLong(), remaining)
                    if (requestExisting(port, requestActivation, readTimeout)) {
                        return AcquireResult.AlreadyRunning(requestActivation)
                    }
                }

                attempts++
                val left = remainingMs(deadline)
                if (left > 0L) {
                    try {
                        Thread.sleep(minOf(RETRY_DELAY_MS, left))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }

            // 3. 旧实例可能刚好退出：再尝试接管一次锁。
            val takeover = tryAcquireLock(lockFile)
            if (takeover != null) {
                val primary = startPrimary(portFile, takeover)
                if (primary != null) return primary
            }

            return AcquireResult.AlreadyRunning(false)
        }

        private fun startPrimary(portFile: File, handle: LockHandle): AcquireResult.Primary? {
            var server: ServerSocket? = null
            try {
                server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
                val port = server.localPort
                val instance = DesktopInstance(portFile, server, handle.channel, handle.lock, port)
                instance.publishPort()
                instance.startListener()
                return AcquireResult.Primary(instance, port)
            } catch (_: IOException) {
                try {
                    server?.close()
                } catch (_: IOException) {
                }
                try {
                    handle.lock.release()
                } catch (_: Exception) {
                }
                try {
                    handle.channel.close()
                } catch (_: IOException) {
                }
                return null
            }
        }

        private fun tryAcquireLock(lockFile: File): LockHandle? {
            var channel: FileChannel? = null
            return try {
                channel = FileChannel.open(
                    lockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE
                )
                val lock = channel.tryLock()
                if (lock == null) {
                    channel.close()
                    null
                } else {
                    LockHandle(channel, lock)
                }
            } catch (_: OverlappingFileLockException) {
                // 同一 JVM 内重复 acquire 会走到这里，不是错误。
                try {
                    channel?.close()
                } catch (_: IOException) {
                }
                null
            } catch (_: IOException) {
                try {
                    channel?.close()
                } catch (_: IOException) {
                }
                null
            }
        }

        private fun readPort(portFile: File): Int? {
            return try {
                if (!portFile.isFile) return null
                portFile.readText().trim().toIntOrNull()?.takeIf { it in 1..65535 }
            } catch (_: IOException) {
                null
            }
        }

        private fun requestExisting(port: Int, requestActivation: Boolean, timeoutMs: Long): Boolean {
            if (timeoutMs <= 0L) return false
            return try {
                Socket().use { socket ->
                    socket.tcpNoDelay = true
                    socket.connect(
                        InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                        minOf(CONNECT_TIMEOUT_MS.toLong(), timeoutMs).toInt().coerceAtLeast(1)
                    )
                    socket.soTimeout = minOf(READ_TIMEOUT_MS.toLong(), timeoutMs).toInt().coerceAtLeast(1)

                    val output = socket.getOutputStream()
                    val command = if (requestActivation) "ACTIVATE" else "PING"
                    output.write("$command\n".toByteArray(Charsets.UTF_8))
                    output.flush()

                    val reply = readLineLimited(
                        InputStreamReader(socket.getInputStream(), Charsets.UTF_8),
                        MAX_COMMAND_LENGTH
                    )
                    reply?.trim() == "OK"
                }
            } catch (_: IOException) {
                false
            }
        }

        private fun readLineLimited(reader: Reader, limit: Int): String? {
            val text = StringBuilder()
            while (true) {
                val value = reader.read()
                if (value == -1) {
                    return if (text.isEmpty()) null else text.toString()
                }
                if (value == '\n'.code) return text.toString()
                if (value == '\r'.code) continue
                if (text.length >= limit) return null
                text.append(value.toChar())
            }
        }

        private fun remainingMs(deadline: Long): Long {
            return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0L)
        }
    }
}
