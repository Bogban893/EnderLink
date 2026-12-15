package org.enderlink.agent.network

import com.google.gson.JsonObject
import org.enderlink.network.groups.GroupRequest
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

/** Local API v1: length-prefixed UTF-8 JSON, 64 KiB requests and up to 8 MiB group responses,
 * authenticated by a private token.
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
    private val worlds: WorldOperationService

    init {
        privateDirectory(directory)
        lockChannel = FileChannel.open(directory.resolve("agent.lock"), CREATE, WRITE)
        lock = try { lockChannel.tryLock() ?: throw IOException("Сетевой агент уже запущен") }
            catch (e: Exception) { lockChannel.close(); throw IOException("Сетевой агент уже запущен", e) }
        service = try { serviceFactory() }
            catch (e: Exception) { listener.close(); lock.release(); lockChannel.close(); workers.shutdownNow(); throw e }
        worlds = WorldOperationService(object : WorldPeerCredentials {
            override fun ownId() = service.worldOwnId()
            override fun sign(payload: ByteArray) = service.worldSign(payload)
            override fun allows(peerId: String) = service.worldAllows(peerId)
        }, journal = directory.resolve("world-operation.json"))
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
        val settings = service.snapshot().settings
        if (settings.autoConnect && settings.selectedServer.isNotBlank()) {
            connectAutomatically()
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
                    if (request.string("command") == "shutdown") {
                        shutdown = true
                        response.addProperty("ok", true)
                        response.addProperty("shutdownRequested", true)
                        // Keep the legacy snapshot when available, but a broken status must not prevent recovery.
                        try { response.add("snapshot", networkJson.toJsonTree(service.snapshot())) } catch (_: IOException) { }
                    } else if (request.string("command") in setOf("groups", "password_groups")) {
                        val operation = GroupRequest.Operation.entries.firstOrNull { it.name.equals(request.string("operation"), true) }
                            ?: throw IOException("Неизвестная операция групп")
                        val groups = service.groups(operation, request.string("groupId"), request.string("targetId"), request.string("name"),
                            request.string("password"))
                        response.addProperty("ok", true)
                        response.add("groups", networkJson.toJsonTree(groups))
                        if (operation in setOf(GroupRequest.Operation.CREATE, GroupRequest.Operation.ACCEPT, GroupRequest.Operation.JOIN))
                            connectAutomatically(groups.result.groups.any { it.accepted })
                    } else if (request.string("command") in setOf("chat_status", "chat_watch", "chat_send")) {
                        when (request.string("command")) {
                            "chat_send" -> response.add("chatSend", networkJson.toJsonTree(
                                service.chatSend(request.string("groupId"), request.string("text"))))
                            else -> response.add("chat", networkJson.toJsonTree(
                                if (request.string("command") == "chat_watch") service.chatWatch(request.number("after", -1))
                                else service.chatSnapshot()))
                        }
                        response.addProperty("ok", true)
                    } else if (request.string("command").startsWith("world_")) {
                        fun port(): Int = request.number("port").takeIf { it in 1..65535 }?.toInt()
                            ?: throw IOException("Некорректный порт передачи")
                        val world = when (request.string("command")) {
                            "world_status" -> worlds.snapshot()
                            "world_watch" -> worlds.watch(request.number("after", -1))
                            "world_start_send" -> {
                                val network = service.snapshot()
                                val host = request.string("host")
                                val peerId = request.string("peerId")
                                if (network.state != "READY" || network.peerIdentities.none { it.id == peerId && it.ipv4 == host })
                                    throw IOException("Получатель не найден по выбранному ID во встроенной сети")
                                worlds.send(Path.of(request.string("repository")), host, port(), peerId)
                            }
                            "world_start_receive" -> {
                                val network = service.snapshot()
                                if (network.state != "READY" || network.ipv4.isBlank())
                                    throw IOException("Встроенная сеть не готова для приёма мира")
                                val bind = request.string("bind")
                                if (bind.isNotBlank() && bind != network.ipv4)
                                    throw IOException("Приём мира разрешён только на своём виртуальном IP")
                                worlds.receive(Path.of(request.string("repository")), network.ipv4, port())
                            }
                            "world_start_tcp_send" -> worlds.sendTcp(Path.of(request.string("repository")), request.string("host"), port())
                            "world_start_tcp_receive" -> worlds.receiveTcp(Path.of(request.string("repository")),
                                request.string("bind").ifBlank { null }, port())
                            "world_start_iroh_send" -> worlds.sendIroh(Path.of(request.string("repository")),
                                Path.of(request.string("profile")), request.string("friend"), request.string("relay").ifBlank { null })
                            "world_start_iroh_receive" -> worlds.receiveIroh(Path.of(request.string("repository")),
                                Path.of(request.string("profile")), request.string("friend").ifBlank { null })
                            "world_start_local" -> worlds.local(networkJson.fromJson(request.getAsJsonObject("operation"),
                                WorldLocalOperation::class.java) ?: throw IOException("Нет параметров операции мира"))
                            "world_approve" -> worlds.approve(request.string("operationId"), request.bool("accepted"))
                            "world_cancel" -> worlds.cancel(request.string("operationId"))
                            else -> throw IOException("Неизвестная операция мира")
                        }
                        response.addProperty("ok", true)
                        response.add("world", networkJson.toJsonTree(world))
                    } else {
                        val snapshot = when (request.string("command")) {
                            "status" -> service.snapshot()
                            "watch" -> service.watch(request.number("after", -1))
                            "select_server" -> service.selectServer(request.bool("useDefault", true), request.string("address"))
                            "select_navigator" -> service.selectNavigator(request.string("address"), request.string("caFile"))
                            "configure" -> service.configure(networkJson.fromJson(request.getAsJsonObject("settings"), NetworkSettings::class.java)
                                ?: throw IOException("Укажите настройки сети"))
                            "import_config" -> service.importConfig(Path.of(request.string("path")))
                            "connect" -> service.connect()
                            "disconnect" -> service.disconnect()
                            "probe" -> service.probe(request.string("peer"))
                            else -> throw IOException("Неизвестная команда локального API")
                        }
                        response.addProperty("ok", true)
                        response.add("snapshot", networkJson.toJsonTree(snapshot))
                    }
                } catch (e: Exception) {
                    response.addProperty("ok", false)
                    response.addProperty("error", if (e is IOException) e.message else "Некорректные настройки или запрос")
                }
                writeFrame(DataOutputStream(socket.getOutputStream()), response.toString(),
                    if (request.string("command") in setOf("groups", "password_groups", "chat_status", "chat_watch")) GROUP_FRAME_LIMIT else LOCAL_FRAME_LIMIT)
            }
        } catch (_: IOException) { /* A disconnected or unauthenticated client does not own the session. */ }
        catch (_: RuntimeException) { /* Reject malformed JSON without echoing credentials. */ }
        finally {
            clients -= socket
            if (shutdown) Thread({ close() }, "enderlink-network-shutdown").start()
        }
    }

    private fun connectAutomatically(acceptedGroup: Boolean? = null) {
        Thread({
            try {
                val network = service.snapshot()
                if (!network.settings.autoConnect || network.settings.selectedServer.isBlank() || network.active) return@Thread
                if (network.settings.coordinatorUrl.isNotBlank()) {
                    val accepted = acceptedGroup ?: service.groups(GroupRequest.Operation.LIST).result.groups.any { it.accepted }
                    if (!accepted) return@Thread
                }
                service.connect()
            } catch (_: Exception) { /* Keep the agent available for group setup or corrected settings. */ }
        }, "enderlink-network-autoconnect").apply { isDaemon = true; start() }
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
            cleanup { worlds.close() }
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

internal const val LOCAL_FRAME_LIMIT = 65536
internal const val GROUP_FRAME_LIMIT = 8 * 1024 * 1024
internal fun readFrame(input: DataInputStream, limit: Int = LOCAL_FRAME_LIMIT): String {
    val size = input.readInt()
    if (size !in 1..limit) throw IOException("Invalid local API frame size")
    val bytes = ByteArray(size)
    input.readFully(bytes)
    return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
}
internal fun writeFrame(output: DataOutputStream, text: String, limit: Int = LOCAL_FRAME_LIMIT) {
    val bytes = text.toByteArray()
    if (bytes.size !in 1..limit) throw IOException("Local API response exceeds size limit")
    output.writeInt(bytes.size); output.write(bytes); output.flush()
}
