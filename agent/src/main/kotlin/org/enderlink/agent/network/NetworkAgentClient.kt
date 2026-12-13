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
    fun selectNavigator(address: String, caFile: String = "") = request("select_navigator") {
        addProperty("address", address); addProperty("caFile", caFile)
    }
    fun configure(settings: NetworkSettings) = request("configure") { add("settings", networkJson.toJsonTree(settings)) }
    fun connect() = request("connect")
    fun disconnect() = request("disconnect")
    fun probe(peer: String) = request("probe") { addProperty("peer", peer) }
    fun importConfig(path: Path) = request("import_config") { addProperty("path", path.toAbsolutePath().normalize().toString()) }
    fun shutdown() = request("shutdown")
    fun chatStatus(): NetworkChatSnapshot = chatRequest("chat_status")
    fun worldStatus(): WorldOperationSnapshot = worldRequest("world_status")
    fun worldWatch(after: Long): WorldOperationSnapshot = worldRequest("world_watch") { addProperty("after", after) }
    fun worldStartSend(repository: Path, host: String, port: Int, peerId: String): WorldOperationSnapshot = worldRequest("world_start_send") {
        addProperty("repository", repository.toAbsolutePath().normalize().toString()); addProperty("host", host)
        addProperty("port", port); addProperty("peerId", peerId)
    }
    fun worldStartReceive(repository: Path, port: Int, bind: String = ""): WorldOperationSnapshot = worldRequest("world_start_receive") {
        addProperty("repository", repository.toAbsolutePath().normalize().toString()); addProperty("bind", bind); addProperty("port", port)
    }
    fun worldStartTcpSend(repository: Path, host: String, port: Int): WorldOperationSnapshot = worldRequest("world_start_tcp_send") {
        addProperty("repository", repository.toAbsolutePath().normalize().toString()); addProperty("host", host); addProperty("port", port)
    }
    fun worldStartTcpReceive(repository: Path, port: Int, bind: String = ""): WorldOperationSnapshot = worldRequest("world_start_tcp_receive") {
        addProperty("repository", repository.toAbsolutePath().normalize().toString()); addProperty("bind", bind); addProperty("port", port)
    }
    fun worldStartIrohSend(repository: Path, profile: Path, friend: String, relay: String? = null): WorldOperationSnapshot = worldRequest("world_start_iroh_send") {
        addProperty("repository", repository.toAbsolutePath().normalize().toString()); addProperty("profile", profile.toAbsolutePath().normalize().toString())
        addProperty("friend", friend); addProperty("relay", relay.orEmpty())
    }
    fun worldStartIrohReceive(repository: Path, profile: Path, friend: String? = null): WorldOperationSnapshot = worldRequest("world_start_iroh_receive") {
        addProperty("repository", repository.toAbsolutePath().normalize().toString()); addProperty("profile", profile.toAbsolutePath().normalize().toString())
        addProperty("friend", friend.orEmpty())
    }
    fun worldStartLocal(operation: WorldLocalOperation): WorldOperationSnapshot = worldRequest("world_start_local") {
        add("operation", networkJson.toJsonTree(operation))
    }
    fun worldApprove(operationId: String, accepted: Boolean): WorldOperationSnapshot = worldRequest("world_approve") {
        addProperty("operationId", operationId); addProperty("accepted", accepted)
    }
    fun worldCancel(operationId: String): WorldOperationSnapshot = worldRequest("world_cancel") {
        addProperty("operationId", operationId)
    }

    private fun worldRequest(command: String, build: JsonObject.() -> Unit = {}): WorldOperationSnapshot {
        val response = requestRaw(command, build)
        return networkJson.fromJson(response.getAsJsonObject("world"), WorldOperationSnapshot::class.java)
            ?: throw IOException("Нет состояния передачи мира")
    }
    fun chatWatch(after: Long): NetworkChatSnapshot = chatRequest("chat_watch") { addProperty("after", after) }
    fun chatSend(groupId: String, text: String): NetworkChatSendResult {
        val response = requestRaw("chat_send") { addProperty("groupId", groupId); addProperty("text", text) }
        return networkJson.fromJson(response.getAsJsonObject("chatSend"), NetworkChatSendResult::class.java)
            ?: throw IOException("Нет подтверждения отправки чата")
    }

    private fun chatRequest(command: String, build: JsonObject.() -> Unit = {}): NetworkChatSnapshot {
        val response = requestRaw(command, build)
        return networkJson.fromJson(response.getAsJsonObject("chat"), NetworkChatSnapshot::class.java)
            ?: throw IOException("Нет состояния чата")
    }
    fun groups(operation: String, groupId: String = "", targetId: String = "", name: String = "",
               password: String = ""): NetworkGroupsSnapshot {
        // A separate command prevents an old agent from silently creating an invitation-only group.
        val command = if (password.isNotEmpty() || operation.equals("join", true)) "password_groups" else "groups"
        val response = requestRaw(command) {
            addProperty("operation", operation); addProperty("groupId", groupId)
            addProperty("targetId", targetId); addProperty("name", name)
            addProperty("password", password)
        }
        return networkJson.fromJson(response.getAsJsonObject("groups"), NetworkGroupsSnapshot::class.java)
            ?: throw IOException("Нет ответа о группах")
    }

    private fun request(command: String, build: JsonObject.() -> Unit = {}): NetworkSnapshot {
        val response = requestRaw(command, build)
        return networkJson.fromJson(response.getAsJsonObject("snapshot"), NetworkSnapshot::class.java)
            ?: throw IOException("Missing agent state")
    }

    private fun requestRaw(command: String, build: JsonObject.() -> Unit = {}): JsonObject {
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
            socket.soTimeout = when (command) {
                "connect" -> 35000; "groups", "password_groups" -> 45000; "chat_send" -> 30000; "probe" -> 16000
                "select_navigator" -> 15000
                "status", "watch" -> 45000
                else -> 12000
            }
            writeFrame(DataOutputStream(socket.getOutputStream()), request.toString())
            val response = jsonObject(readFrame(DataInputStream(socket.getInputStream()),
                if (command in setOf("groups", "password_groups", "chat_status", "chat_watch")) GROUP_FRAME_LIMIT else LOCAL_FRAME_LIMIT))
            if (response.number("version") != 1L) throw IOException("Unsupported local API version")
            if (!response.bool("ok")) throw IOException(response.string("error", "Ошибка сетевого агента"))
            return response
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
                    for (key in listOf("enderlink.network.server", "enderlink.network.coordinator", "enderlink.network.helper", "enderlink.language")) {
                        System.getProperty(key)?.let { command += "-D$key=$it" }
                    }
                    command += listOf("-cp", System.getProperty("enderlink.agent.classpath") ?: System.getProperty("java.class.path"),
                        "org.enderlink.agent.MainKt",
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
