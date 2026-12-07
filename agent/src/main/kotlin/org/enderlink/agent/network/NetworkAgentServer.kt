package org.enderlink.agent.network

import com.google.gson.JsonObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Local API v1: length-prefixed UTF-8 JSON, 64 KiB, authenticated by a private token.
 * One request per TCP connection; binds only 127.0.0.1. Not an HTTP/browser API.
 */
class NetworkAgentServer(
    private val directory: Path,
    private val serviceFactory: () -> NetworkService = { NetworkService(directory) },
) : Closeable {
    private val closed = AtomicBoolean()
    private val readyToExit = java.util.concurrent.CountDownLatch(1)
    private val listener = ServerSocket()
    private val clients = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        { task -> Thread(task, "enderlink-network-api").apply { isDaemon = true } })
    private val token = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val lockChannel: FileChannel
    private val lock: java.nio.channels.FileLock
    private val service: NetworkService

    init {
        privateDirectory(directory)
        lockChannel = FileChannel.open(directory.resolve("agent.lock"), CREATE, WRITE)
        lock = try { lockChannel.tryLock() ?: throw IOException("Сетевой агент уже запущен") }
            catch (e: Exception) { lockChannel.close(); throw IOException("Сетевой агент уже запущен", e) }
        service = try { serviceFactory() }
            catch (e: Exception) { listener.close(); lock.release(); lockChannel.close(); workers.shutdownNow(); throw e }
        try {
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            writePrivateJson(directory.resolve("endpoint.json"), mapOf("version" to 1, "port" to listener.localPort,
                "pid" to ProcessHandle.current().pid(), "token" to token))
        } catch (e: Exception) {
            runCatching { service.close() }.exceptionOrNull()?.let(e::addSuppressed)
            listener.close(); lock.release(); lockChannel.close(); workers.shutdownNow(); throw e
        }
    }

    fun serve() {
        if (service.snapshot().settings.autoConnect) {
            try { service.connect() } catch (_: IOException) { /* User can correct deployment settings through the API. */ }
        }
        try {
            while (!closed.get()) {
                val socket = listener.accept()
                clients += socket
                try { workers.execute { handle(socket) } }
                catch (_: java.util.concurrent.RejectedExecutionException) { clients -= socket; socket.close() }
            }
        } catch (e: IOException) { if (!closed.get()) throw e }
        finally { if (!closed.get()) close() }
        readyToExit.await()
    }

    private fun handle(socket: Socket) {
        var shutdown = false
        try {
            socket.use {
                socket.soTimeout = 12000
                val request = jsonObject(readFrame(DataInputStream(socket.getInputStream())))
                if (request.number("version") != 1L || !MessageDigest.isEqual(request.string("token").toByteArray(), token.toByteArray())) return
                val response = JsonObject().apply { addProperty("version", 1) }
                try {
                    val snapshot = when (request.string("command")) {
                        "status" -> service.snapshot()
                        "watch" -> service.watch(request.number("after", -1))
                        "select_server" -> service.selectServer(request.bool("useDefault", true), request.string("address"))
                        "configure" -> service.configure(networkJson.fromJson(request.getAsJsonObject("settings"), NetworkSettings::class.java)
                            ?: throw IOException("Укажите настройки сети"))
                        "import_config" -> service.importConfig(Path.of(request.string("path")))
                        "connect" -> service.connect()
                        "disconnect" -> service.disconnect()
                        "probe" -> service.probe(request.string("peer"))
                        "shutdown" -> { shutdown = true; service.snapshot() }
                        else -> throw IOException("Неизвестная команда локального API")
                    }
                    response.addProperty("ok", true)
                    response.add("snapshot", networkJson.toJsonTree(snapshot))
                } catch (e: Exception) {
                    response.addProperty("ok", false)
                    response.addProperty("error", if (e is IOException) e.message else "Некорректные настройки или запрос")
                }
                writeFrame(DataOutputStream(socket.getOutputStream()), response.toString())
            }
        } catch (_: IOException) { /* A disconnected or unauthenticated client does not own the session. */ }
        catch (_: RuntimeException) { /* Reject malformed JSON without echoing credentials. */ }
        finally {
            clients -= socket
            if (shutdown) Thread({ close() }, "enderlink-network-shutdown").start()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var failure: Exception? = null
        fun cleanup(action: () -> Unit) {
            try { action() }
            catch (e: Exception) {
                val previous = failure
                if (previous == null) failure = e else previous.addSuppressed(e)
            }
        }
        try {
            cleanup { listener.close() }
            cleanup { service.close() }
            clients.forEach { cleanup { it.close() } }
            cleanup { workers.shutdownNow() }
            cleanup { Files.deleteIfExists(directory.resolve("endpoint.json")) }
            cleanup { lock.release() }
            cleanup { lockChannel.close() }
        } finally {
            readyToExit.countDown()
        }
        failure?.let { throw if (it is IOException) it else IOException("Не удалось полностью остановить сетевой агент", it) }
    }
}

internal fun readFrame(input: DataInputStream): String {
    val size = input.readInt()
    if (size !in 1..65536) throw IOException("Invalid local API frame size")
    val bytes = ByteArray(size)
    input.readFully(bytes)
    return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
}
internal fun writeFrame(output: DataOutputStream, text: String) {
    val bytes = text.toByteArray()
    if (bytes.size !in 1..65536) throw IOException("Local API response exceeds size limit")
    output.writeInt(bytes.size); output.write(bytes); output.flush()
}
