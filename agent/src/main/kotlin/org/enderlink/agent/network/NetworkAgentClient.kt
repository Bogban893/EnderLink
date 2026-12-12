package org.enderlink.agent.network

import com.google.gson.JsonObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit

/** Thread-safe client; close cancels pending requests, never stops the shared agent. */
class NetworkAgentClient(private val directory: Path = NetworkDefaults.directory()) : Closeable {
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var closed = false

    fun status() = request("status")
    fun watch(after: Long) = request("watch") { addProperty("after", after) }
    fun selectServer(useDefault: Boolean, address: String = "") = request("select_server") {
        addProperty("useDefault", useDefault); addProperty("address", address)
    }
    fun configure(settings: NetworkSettings) = request("configure") { add("settings", networkJson.toJsonTree(settings)) }
    fun connect() = request("connect")
    fun disconnect() = request("disconnect")
    fun probe(peer: String) = request("probe") { addProperty("peer", peer) }
    fun importConfig(path: Path) = request("import_config") { addProperty("path", path.toAbsolutePath().normalize().toString()) }
    fun shutdown() = request("shutdown")

    private fun request(command: String, build: JsonObject.() -> Unit = {}): NetworkSnapshot {
        if (closed) throw IOException("Клиент агента закрыт")
        val endpoint = readPrivateJson(directory.resolve("endpoint.json"), 2048)
        val port = endpoint.number("port").takeIf { it in 1..65535 }?.toInt() ?: throw IOException("Invalid agent endpoint")
        if (endpoint.number("version") != 1L) throw IOException("Unsupported local API version")
        val request = JsonObject().apply {
            addProperty("version", 1); addProperty("token", endpoint.string("token")); addProperty("command", command); build()
        }
        val socket = Socket()
        sockets += socket
        try {
            if (closed) throw IOException("Клиент агента закрыт")
            socket.connect(InetSocketAddress("127.0.0.1", port), 1500)
            socket.soTimeout = if (command == "probe") 16000 else 12000
            writeFrame(DataOutputStream(socket.getOutputStream()), request.toString())
            val response = jsonObject(readFrame(DataInputStream(socket.getInputStream())))
            if (response.number("version") != 1L) throw IOException("Unsupported local API version")
            if (!response.bool("ok")) throw IOException(response.string("error", "Ошибка сетевого агента"))
            return networkJson.fromJson(response.getAsJsonObject("snapshot"), NetworkSnapshot::class.java)
                ?: throw IOException("Missing agent state")
        } finally { sockets -= socket; socket.close() }
    }

    /** Starts a separate ordinary-user JVM once; returns only after its API responds. */
    fun ensureRunning(): NetworkSnapshot {
        runCatching { status() }.getOrNull()?.let { return it }
        privateDirectory(directory)
        FileChannel.open(directory.resolve("start.lock"), CREATE, WRITE).use { channel ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var lock: java.nio.channels.FileLock? = null
            while (lock == null && System.nanoTime() < deadline) {
                lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (lock == null) Thread.sleep(100)
            }
            val acquired = lock ?: throw IOException("Истекло время ожидания запуска агента")
            acquired.use {
                runCatching { status() }.getOrNull()?.let { return it }
                val ownerChannel = FileChannel.open(directory.resolve("agent.lock"), CREATE, WRITE)
                val free = ownerChannel.use {
                    try { it.tryLock()?.use { true } ?: false } catch (_: OverlappingFileLockException) { false }
                }
                var process: Process? = null
                if (free) {
                    val windows = System.getProperty("os.name").lowercase().contains("windows")
                    val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "javaw.exe" else "java").toString()
                    val command = mutableListOf(java)
                    for (key in listOf("enderlink.network.server", "enderlink.network.helper")) {
                        System.getProperty(key)?.let { command += "-D$key=$it" }
                    }
                    command += listOf("-cp", System.getProperty("java.class.path"), "org.enderlink.agent.MainKt",
                        "network-service", "--state", directory.toAbsolutePath().normalize().toString())
                    process = ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
                    process.outputStream.close()
                }
                while (System.nanoTime() < deadline) {
                    runCatching { status() }.getOrNull()?.let { return it }
                    if (process != null && !process.isAlive) throw IOException("Сетевой агент не запустился. Проверьте права и settings.json в $directory")
                    Thread.sleep(100)
                }
                throw IOException("Не удалось подключиться к локальному агенту в $directory")
            }
        }
    }

    override fun close() { closed = true; sockets.forEach { runCatching { it.close() } } }
}
