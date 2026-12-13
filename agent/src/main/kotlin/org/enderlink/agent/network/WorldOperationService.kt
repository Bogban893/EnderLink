package org.enderlink.agent.network

import org.enderlink.network.connection.Endpoint
import org.enderlink.network.connection.Connection
import org.enderlink.network.iroh.IrohNode
import org.enderlink.network.iroh.IrohProfile
import org.enderlink.network.iroh.IrohPurpose
import org.enderlink.agent.minecraft.MinecraftSaves
import org.enderlink.world.PlayerProfileChoice
import org.enderlink.world.PlayerProfileConflictException
import org.enderlink.worldtransfer.ParentFingerprint
import org.enderlink.network.TransferRejectedException
import org.enderlink.network.tcp.TcpConnection
import org.enderlink.network.tcp.TcpListener
import org.enderlink.world.WorldManifest
import org.enderlink.world.WorldEntryType
import org.enderlink.world.WorldConflictException
import org.enderlink.world.WorldRepository
import org.enderlink.worldtransfer.WorldTransfer
import org.enderlink.worldtransfer.WorldTransferPhase
import org.enderlink.worldtransfer.WorldTransferStats
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

data class IncomingWorld(val worldId: String, val versionId: String, val fileCount: Int, val totalBytes: Long)

data class WorldLocalOperation(
    val kind: String, val repository: String, val source: String = "", val saves: String = "",
    val name: String = "", val owner: String = "", val guest: String = "",
    val version: String = "", val parentFingerprint: ParentFingerprint? = null, val playerChoice: String = "",
)

data class WorldOperationSnapshot(
    val sequence: Long,
    val operationId: String,
    val state: String,
    val kind: String,
    val phase: String,
    val completedBytes: Long,
    val totalBytes: Long,
    val incoming: IncomingWorld? = null,
    val result: WorldTransferStats? = null,
    val error: String = "",
    val peerId: String = "",
    val failureKind: String = "",
    val conflictLocal: String = "",
    val conflictIncoming: String = "",
    val repository: String = "",
    val versionId: String = "",
    val directory: String = "",
    val replacedFiles: Int = 0,
    val reusedFiles: Int = 0,
    val cachedFiles: Int = 0,
    val conflictOwner: String = "",
    val conflictGuest: String = "",
)

/** Owns one world mutation or transfer across local API clients. */
class WorldOperationService(private val credentials: WorldPeerCredentials,
                            private val approvalTimeoutMillis: Long = 240_000,
                            private val journal: Path? = null) : Closeable {
    init { require(approvalTimeoutMillis > 0) }
    private val mutex = Object()
    private var current = restore()
    private var worker: Thread? = null
    private var resource: AutoCloseable? = null
    private var cancelled = false
    private var approval: Boolean? = null
    private var closed = false

    fun snapshot(): WorldOperationSnapshot = synchronized(mutex) { current }

    fun watch(after: Long, timeoutMillis: Long = 8000): WorldOperationSnapshot = synchronized(mutex) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceIn(0, 8000))
        while (current.sequence <= after && !closed) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) break
            mutex.wait(remaining.coerceAtLeast(1))
        }
        current
    }

    fun send(repository: Path, host: String, port: Int, expectedPeerId: String): WorldOperationSnapshot =
        start("SEND", repository, host, port, expectedPeerId, "VPN")
    fun receive(repository: Path, bind: String?, port: Int): WorldOperationSnapshot = start("RECEIVE", repository, bind, port, "", "VPN")
    fun sendTcp(repository: Path, host: String, port: Int): WorldOperationSnapshot =
        start("SEND", repository, host, port, "", "TCP")
    fun receiveTcp(repository: Path, bind: String?, port: Int): WorldOperationSnapshot =
        start("RECEIVE", repository, bind, port, "", "TCP")
    fun sendIroh(repository: Path, profile: Path, friend: String, relay: String?): WorldOperationSnapshot =
        start("SEND", repository, null, 0, friend, "IROH", profile, relay)
    fun receiveIroh(repository: Path, profile: Path, friend: String?): WorldOperationSnapshot =
        start("RECEIVE", repository, null, 0, friend.orEmpty(), "IROH", profile)

    private fun start(kind: String, repository: Path, host: String?, port: Int, peerId: String,
                      transport: String, profile: Path? = null, relay: String? = null): WorldOperationSnapshot = synchronized(mutex) {
        if (closed) throw IOException("Агент остановлен")
        if (worker?.isAlive == true) throw IOException("Другая передача мира ещё выполняется")
        if (transport != "IROH" && (port !in 1..65535 || kind == "SEND" && host.isNullOrBlank()))
            throw IOException("Некорректный адрес передачи")
        if (kind == "SEND" && transport == "VPN") org.enderlink.network.iroh.canonicalEnderLinkId(peerId)
        if (kind == "SEND" && transport == "IROH" && peerId.isBlank()) throw IOException("Укажите имя друга iroh")
        val root = repository.toAbsolutePath().normalize()
        if (root.parent == null) throw IOException("Укажите отдельный каталог хранилища мира")
        cancelled = false
        approval = null
        val next = WorldOperationSnapshot(current.sequence + 1, UUID.randomUUID().toString(), "RUNNING", kind, "CONNECTING", 0, 0,
            peerId = peerId, repository = root.toString())
        persist(next)
        current = next
        val id = current.operationId
        worker = Thread({ run(id, kind, root, host, port, peerId, transport, profile, relay) }, "enderlink-world-operation").apply { isDaemon = true; start() }
        mutex.notifyAll()
        current
    }

    fun local(request: WorldLocalOperation): WorldOperationSnapshot = synchronized(mutex) {
        if (closed) throw IOException("Агент остановлен")
        if (worker?.isAlive == true) throw IOException("Другая операция мира ещё выполняется")
        if (request.kind !in setOf("PUBLISH", "INSTALL", "CACHE", "PREPARE_OWNER", "IMPORT_OWNER", "CHECKOUT"))
            throw IOException("Неизвестная операция мира")
        val root = Path.of(request.repository).toAbsolutePath().normalize()
        if (root.parent == null) throw IOException("Укажите отдельный каталог хранилища мира")
        cancelled = false
        approval = null
        val next = WorldOperationSnapshot(current.sequence + 1, UUID.randomUUID().toString(), "RUNNING", request.kind,
            "PREPARING", 0, 0, repository = root.toString())
        persist(next)
        current = next
        worker = Thread({ runLocal(next.operationId, request.copy(repository = root.toString())) },
            "enderlink-world-local").apply { isDaemon = true; start() }
        mutex.notifyAll()
        current
    }

    fun approve(operationId: String, accepted: Boolean): WorldOperationSnapshot = synchronized(mutex) {
        if (current.operationId != operationId || current.state != "WAITING_APPROVAL" || approval != null)
            throw IOException("Нет ожидающей подтверждения передачи")
        approval = accepted
        update { it.copy(state = "RUNNING", phase = if (accepted) "READINESS" else "DECLINED") }
        current
    }

    fun cancel(operationId: String): WorldOperationSnapshot = synchronized(mutex) {
        if (current.operationId != operationId || current.state !in setOf("RUNNING", "WAITING_APPROVAL"))
            throw IOException("Передача уже завершена или не найдена")
        if (current.phase == "ACTIVATION") throw IOException("Активация проверенной версии уже началась; дождитесь завершения")
        cancelled = true
        approval = false
        runCatching { resource?.close() }
        update { it.copy(state = "CANCELLING") }
        current
    }

    private fun run(id: String, kind: String, root: Path, host: String?, port: Int, peerId: String,
                    transport: String, profilePath: Path?, relay: String?) {
        try {
            val repository = WorldRepository(root)
            val result = if (transport == "IROH") {
                IrohProfile.open(profilePath ?: IrohProfile.defaultDirectory()).use { profile ->
                    IrohNode.open(profile, log = {}).use { node ->
                        track(node)
                        update { it.copy(phase = if (kind == "SEND") "CONNECTING" else "LISTENING") }
                        val connection = if (kind == "SEND") node.connect(peerId, IrohPurpose.TRANSFER, relay)
                            else node.accept(IrohPurpose.TRANSFER, peerId.ifBlank { null })
                        connection.use {
                            track(AutoCloseable { it.abort() })
                            it.readTimeoutMs = 300_000
                            transfer(repository, it, kind)
                        }
                    }
                }
            } else if (kind == "SEND") {
                val connection = TcpConnection.connect(Endpoint(requireNotNull(host), port))
                connection.use {
                    track(it)
                    // A human may need time to inspect and approve the incoming version.
                    it.readTimeoutMs = 300_000
                    transfer(repository, if (transport == "VPN") WorldPeerAuth.sender(it, credentials, peerId) else it, kind)
                }
            } else {
                TcpListener.open(port, host).use { listener ->
                    track(listener)
                    update { it.copy(phase = "LISTENING") }
                    listener.accept().use { connection ->
                        track(connection)
                        connection.readTimeoutMs = 300_000
                        val secured = if (transport == "VPN") {
                            val (signedPeer, authenticated) = WorldPeerAuth.receiver(connection, credentials)
                            update { it.copy(peerId = signedPeer) }
                            authenticated
                        } else connection
                        transfer(repository, secured, kind)
                    }
                }
            }
            synchronized(mutex) {
                if (current.operationId == id) {
                    resource = null
                    worker = null
                    update { it.copy(state = "SUCCEEDED", phase = "COMPLETE", result = result) }
                }
            }
        } catch (error: Exception) {
            synchronized(mutex) {
                if (current.operationId == id) {
                    resource = null
                    worker = null
                    update {
                    it.copy(state = if (cancelled) "CANCELLED" else "FAILED", phase = "",
                        error = if (cancelled) "Передача отменена" else error.message?.take(1000) ?: "Ошибка передачи мира",
                        failureKind = when (error) {
                            is WorldConflictException -> "CONFLICT"
                            is TransferRejectedException -> "REJECTED"
                            else -> "ERROR"
                        },
                        conflictLocal = (error as? WorldConflictException)?.local.orEmpty(),
                        conflictIncoming = (error as? WorldConflictException)?.incoming.orEmpty())
                    }
                }
            }
        } finally {
            synchronized(mutex) { resource = null; mutex.notifyAll() }
        }
    }

    private fun transfer(repository: WorldRepository, connection: Connection, kind: String): WorldTransferStats =
        if (kind == "SEND") WorldTransfer.send(repository, connection, ::progress, ::phase)
        else WorldTransfer.receive(repository, connection, ::progress, ::approveIncoming, ::phase)

    private fun runLocal(id: String, request: WorldLocalOperation) {
        try {
            val repository = WorldRepository(Path.of(request.repository))
            val owner = request.owner.takeIf(String::isNotBlank)?.let(UUID::fromString)
            val guest = request.guest.takeIf(String::isNotBlank)?.let(UUID::fromString)
            val saves = request.saves.takeIf(String::isNotBlank)?.let(Path::of)
            val choice = request.playerChoice.takeIf(String::isNotBlank)?.let(PlayerProfileChoice::valueOf)
            // These operations may change the active version or a Minecraft save; cancellation is disabled here.
            update { it.copy(phase = "ACTIVATION") }
            val result = when (request.kind) {
                "PUBLISH" -> {
                    val manifest = if (request.source.isNotBlank())
                        MinecraftSaves.publish(repository, Path.of(request.source), saves, owner, guest)
                    else if (owner != null && guest != null) {
                        MinecraftSaves.requireClosed(repository.workingDirectory)
                        repository.preparePublishedLanOwner(owner, guest)
                    } else repository.current() ?: throw IOException("Нет опубликованной версии мира")
                    WorldOperationSnapshot(0, id, "SUCCEEDED", request.kind, "COMPLETE", 0, 0,
                        versionId = manifest.versionId, repository = request.repository)
                }
                "INSTALL" -> {
                    val installed = MinecraftSaves.install(repository, requireNotNull(saves), request.name,
                        request.parentFingerprint, owner, guest) { conflict -> choice ?: throw conflict }
                    WorldOperationSnapshot(0, id, "SUCCEEDED", request.kind, "COMPLETE", 0, 0,
                        versionId = installed.versionId, directory = installed.directory.toString(),
                        replacedFiles = installed.replacedFiles, reusedFiles = installed.reusedFiles, repository = request.repository)
                }
                "CACHE" -> {
                    val count = MinecraftSaves.cacheExisting(repository, requireNotNull(saves), request.name)
                    WorldOperationSnapshot(0, id, "SUCCEEDED", request.kind, "COMPLETE", 0, 0,
                        cachedFiles = count, repository = request.repository)
                }
                "PREPARE_OWNER" -> {
                    MinecraftSaves.requireClosed(repository.workingDirectory)
                    val manifest = repository.preparePublishedLanOwner(requireNotNull(owner), requireNotNull(guest))
                    WorldOperationSnapshot(0, id, "SUCCEEDED", request.kind, "COMPLETE", 0, 0,
                        versionId = manifest.versionId, repository = request.repository)
                }
                "IMPORT_OWNER" -> {
                    val manifest = repository.importLegacyPlayer(requireNotNull(owner))
                    WorldOperationSnapshot(0, id, "SUCCEEDED", request.kind, "COMPLETE", 0, 0,
                        versionId = manifest.versionId, repository = request.repository)
                }
                "CHECKOUT" -> {
                    repository.checkout(request.version)
                    WorldOperationSnapshot(0, id, "SUCCEEDED", request.kind, "COMPLETE", 0, 0,
                        versionId = request.version, repository = request.repository)
                }
                else -> throw IOException("Неизвестная операция мира")
            }
            synchronized(mutex) { if (current.operationId == id) {
                worker = null
                update { result.copy(sequence = it.sequence) }
            } }
        } catch (error: Exception) {
            synchronized(mutex) {
                if (current.operationId == id) {
                    worker = null
                    update { it.copy(state = "FAILED", phase = "", error = error.message.orEmpty().take(1000),
                    failureKind = if (error is PlayerProfileConflictException) "PLAYER_CONFLICT" else "ERROR",
                    conflictOwner = (error as? PlayerProfileConflictException)?.owner?.toString().orEmpty(),
                    conflictGuest = (error as? PlayerProfileConflictException)?.guest?.toString().orEmpty()) }
                }
            }
        } finally { synchronized(mutex) { mutex.notifyAll() } }
    }

    private fun track(next: AutoCloseable) = synchronized(mutex) {
        if (cancelled || closed) { next.close(); throw InterruptedIOException("Передача отменена") }
        resource = next
    }

    private fun progress(done: Long, total: Long) = synchronized(mutex) {
        if (cancelled) throw InterruptedIOException("Передача отменена")
        if (done >= 0 && total >= 0 && done <= total &&
            (done != current.completedBytes || total != current.totalBytes)) update { it.copy(completedBytes = done, totalBytes = total) }
    }

    private fun phase(value: WorldTransferPhase) = synchronized(mutex) {
        if (cancelled) throw InterruptedIOException("Передача отменена")
        update { it.copy(phase = value.name) }
    }

    private fun approveIncoming(manifest: WorldManifest): Boolean = synchronized(mutex) {
        update { it.copy(state = "WAITING_APPROVAL", phase = "READINESS",
            incoming = IncomingWorld(manifest.worldId, manifest.versionId, manifest.entries.count { entry -> entry.type == WorldEntryType.FILE },
                manifest.entries.sumOf { entry -> entry.size })) }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(approvalTimeoutMillis)
        while (approval == null && !cancelled && !closed) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) throw IOException("Время подтверждения приёма мира истекло")
            mutex.wait(remaining.coerceAtLeast(1))
        }
        if (cancelled || closed) throw InterruptedIOException("Передача отменена")
        approval == true
    }

    private fun update(change: (WorldOperationSnapshot) -> WorldOperationSnapshot) = synchronized(mutex) {
        val previous = current
        current = change(previous).copy(sequence = previous.sequence + 1)
        if (previous.state != current.state || previous.phase != current.phase || current.state in setOf("SUCCEEDED", "FAILED", "CANCELLED"))
            runCatching { persist(current) }
        mutex.notifyAll()
    }

    private fun restore(): WorldOperationSnapshot {
        val empty = WorldOperationSnapshot(0, "", "IDLE", "", "", 0, 0)
        val path = journal ?: return empty
        if (!Files.exists(path)) return empty
        val saved = runCatching { networkJson.fromJson(readPrivateJson(path), WorldOperationSnapshot::class.java) }.getOrNull()
            ?: return empty
        if (saved.operationId.orEmpty().isBlank() || saved.sequence < 0 || saved.state !in setOf(
                "RUNNING", "WAITING_APPROVAL", "CANCELLING", "SUCCEEDED", "FAILED", "CANCELLED")) return empty
        if (saved.state in setOf("SUCCEEDED", "FAILED", "CANCELLED")) return saved
        val interrupted = saved.copy(sequence = saved.sequence + 1, state = "FAILED", phase = "",
            error = "Агент перезапущен во время передачи; проверьте хранилище мира", failureKind = "ERROR")
        runCatching { persist(interrupted) }
        return interrupted
    }

    private fun persist(snapshot: WorldOperationSnapshot) {
        journal?.let { writePrivateJson(it, snapshot) }
    }

    override fun close() {
        val active = synchronized(mutex) {
            if (closed) return
            closed = true
            if (current.phase != "ACTIVATION") {
                cancelled = true
                approval = false
                runCatching { resource?.close() }
            }
            mutex.notifyAll()
            worker
        }
        // A repository activation must finish before the agent process exits.
        if (active != Thread.currentThread()) active?.join()
    }
}
