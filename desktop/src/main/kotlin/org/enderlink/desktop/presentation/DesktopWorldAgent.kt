package org.enderlink.desktop.presentation

import org.enderlink.agent.network.IncomingWorld
import org.enderlink.agent.network.NetworkAgentClient
import org.enderlink.agent.network.WorldOperationSnapshot
import org.enderlink.agent.network.WorldLocalOperation
import org.enderlink.agent.minecraft.MinecraftInstallResult
import org.enderlink.desktop.i18n.messages
import org.enderlink.network.TransferRejectedException
import org.enderlink.world.WorldConflictException
import org.enderlink.world.PlayerProfileChoice
import org.enderlink.world.PlayerProfileConflictException
import org.enderlink.worldtransfer.ParentFingerprint
import org.enderlink.worldtransfer.WorldTransferStats
import java.io.IOException
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Bridges the shared agent's long-lived world operation to one Desktop job. All calls block off the EDT. */
internal class DesktopWorldAgent {
    private val active = AtomicReference<String?>()
    private val cancelled = AtomicBoolean()

    fun begin() { cancelled.set(false) }

    fun send(repository: Path, host: String, port: Int, peerId: String,
             status: (String) -> Unit, progress: (Long, Long) -> Unit): WorldTransferStats =
        NetworkAgentClient().use { client ->
            client.ensureRunning()
            run(client, client.worldStartSend(repository, host, port, peerId), status, progress)
        }

    fun sendTcp(repository: Path, host: String, port: Int,
                status: (String) -> Unit, progress: (Long, Long) -> Unit): WorldTransferStats =
        NetworkAgentClient().use { client ->
            client.ensureRunning()
            run(client, client.worldStartTcpSend(repository, host, port), status, progress)
        }

    fun receive(repository: Path, port: Int, bind: String,
                approve: (IncomingWorld, String) -> Boolean,
                status: (String) -> Unit, progress: (Long, Long) -> Unit): WorldTransferStats =
        NetworkAgentClient().use { client ->
            client.ensureRunning()
            run(client, client.worldStartReceive(repository, port, bind), status, progress, approve)
        }

    fun receiveTcp(repository: Path, port: Int, approve: (IncomingWorld, String) -> Boolean,
                   status: (String) -> Unit, progress: (Long, Long) -> Unit): WorldTransferStats =
        NetworkAgentClient().use { client ->
            client.ensureRunning()
            run(client, client.worldStartTcpReceive(repository, port), status, progress, approve)
        }

    fun publish(repository: Path, source: Path?, saves: Path?, owner: UUID?, guest: UUID?): String =
        local(WorldLocalOperation("PUBLISH", repository.toString(), source?.toString().orEmpty(), saves?.toString().orEmpty(),
            owner = owner?.toString().orEmpty(), guest = guest?.toString().orEmpty())).versionId

    fun cache(repository: Path, saves: Path, name: String): Int =
        local(WorldLocalOperation("CACHE", repository.toString(), saves = saves.toString(), name = name)).cachedFiles

    fun importOwner(repository: Path, owner: UUID): String =
        local(WorldLocalOperation("IMPORT_OWNER", repository.toString(), owner = owner.toString())).versionId

    fun checkout(repository: Path, version: String): String =
        local(WorldLocalOperation("CHECKOUT", repository.toString(), version = version)).versionId

    fun install(repository: Path, saves: Path, name: String, parent: ParentFingerprint?, owner: UUID, guest: UUID?,
                choose: (PlayerProfileConflictException) -> PlayerProfileChoice): MinecraftInstallResult {
        val request = WorldLocalOperation("INSTALL", repository.toString(), saves = saves.toString(), name = name,
            owner = owner.toString(), guest = guest?.toString().orEmpty(), parentFingerprint = parent)
        val completed = try { local(request) } catch (conflict: PlayerProfileConflictException) {
            local(request.copy(playerChoice = choose(conflict).name))
        }
        return MinecraftInstallResult(Path.of(completed.directory), completed.versionId, completed.replacedFiles, completed.reusedFiles)
    }

    private fun local(operation: WorldLocalOperation): WorldOperationSnapshot = NetworkAgentClient().use { client ->
        client.ensureRunning()
        await(client, client.worldStartLocal(operation), {}, { _, _ -> })
    }

    fun cancel() {
        cancelled.set(true)
        val operationId = active.get() ?: return
        NetworkAgentClient().use { client -> client.worldCancel(operationId) }
    }

    private fun run(client: NetworkAgentClient, started: WorldOperationSnapshot,
                    status: (String) -> Unit, progress: (Long, Long) -> Unit,
                    approve: ((IncomingWorld, String) -> Boolean)? = null): WorldTransferStats =
        await(client, started, status, progress, approve).result ?: throw IOException("Нет результата передачи мира")

    private fun await(client: NetworkAgentClient, started: WorldOperationSnapshot,
                    status: (String) -> Unit, progress: (Long, Long) -> Unit,
                    approve: ((IncomingWorld, String) -> Boolean)? = null): WorldOperationSnapshot {
        active.set(started.operationId)
        if (cancelled.get()) client.worldCancel(started.operationId)
        var snapshot = started
        var lastPhase = ""
        try {
            while (true) {
                if (snapshot.phase != lastPhase) {
                    lastPhase = snapshot.phase
                    val key = when (lastPhase) {
                        "CONNECTING" -> "transfer.connectingAgent"
                        "LISTENING" -> "transfer.waitingAgent"
                        "MANIFEST" -> "transfer.manifest"
                        "READINESS" -> "transfer.readiness"
                        "OBJECTS" -> "transfer.objects"
                        "ACTIVATION" -> "transfer.activation"
                        "CONFIRMATION" -> "transfer.confirmation"
                        else -> null
                    }
                    if (key != null) status(messages.text(key))
                }
                progress(snapshot.completedBytes, snapshot.totalBytes)
                when (snapshot.state) {
                    "SUCCEEDED" -> return snapshot
                    "CANCELLED" -> throw InterruptedException(messages.text("status.cancelled"))
                    "FAILED" -> throw when (snapshot.failureKind) {
                        "CONFLICT" -> WorldConflictException(snapshot.conflictLocal.ifBlank { null }, snapshot.conflictIncoming)
                        "PLAYER_CONFLICT" -> PlayerProfileConflictException(UUID.fromString(snapshot.conflictOwner), UUID.fromString(snapshot.conflictGuest))
                        "REJECTED" -> TransferRejectedException()
                        else -> IOException(snapshot.error.ifBlank { "Ошибка передачи мира" })
                    }
                    "WAITING_APPROVAL" -> {
                        val incoming = snapshot.incoming ?: throw IOException("Нет данных входящего мира")
                        val accepted = try { approve?.invoke(incoming, snapshot.peerId) ?: false }
                            catch (error: Exception) {
                                runCatching { client.worldApprove(snapshot.operationId, false) }
                                throw error
                            }
                        snapshot = try { client.worldApprove(snapshot.operationId, accepted) }
                            catch (error: IOException) {
                                client.worldStatus().takeIf { it.operationId == snapshot.operationId && it.state != "WAITING_APPROVAL" }
                                    ?: throw error
                            }
                    }
                    else -> snapshot = client.worldWatch(snapshot.sequence)
                }
            }
        } finally { active.compareAndSet(started.operationId, null) }
    }
}
