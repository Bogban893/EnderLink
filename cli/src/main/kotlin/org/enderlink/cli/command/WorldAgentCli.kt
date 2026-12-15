package org.enderlink.cli.command

import org.enderlink.agent.network.NetworkAgentClient
import org.enderlink.agent.network.WorldOperationSnapshot
import org.enderlink.agent.network.WorldLocalOperation
import org.enderlink.network.iroh.IrohProfile
import org.enderlink.network.TransferRejectedException
import org.enderlink.world.WorldConflictException
import org.enderlink.world.PlayerProfileConflictException
import org.enderlink.worldtransfer.WorldTransferPhase
import org.enderlink.worldtransfer.WorldTransferStats
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

/** Watches a shared agent operation; the CLI process does not own its lifetime. */
internal class WorldAgentCli(private val report: (String) -> Unit, private val control: OperationControl) {
    fun send(repository: Path, peerId: String, host: String?, port: Int,
             progress: (Long, Long) -> Unit, phase: (WorldTransferPhase) -> Unit): WorldTransferStats =
        NetworkAgentClient().use { client ->
            val network = client.ensureRunning()
            if (network.state != "READY") throw IOException("Встроенная сеть не готова")
            val addresses = network.peerIdentities.orEmpty().filter { it.id == peerId }.map { it.ipv4 }
            val address = when {
                host != null && host in addresses -> host
                host != null -> throw IOException("Указанный --host не принадлежит выбранному ID в этой сети")
                addresses.size == 1 -> addresses.single()
                addresses.isEmpty() -> throw IOException("Участник с этим ID не виден во встроенной сети")
                else -> throw IOException("У участника несколько устройств; укажите --host нужного виртуального IP")
            }
            control.checkCancelled()
            run(client, client.worldStartSend(repository, address, port, peerId), progress, phase)
        }

    fun receive(repository: Path, port: Int,
                progress: (Long, Long) -> Unit, phase: (WorldTransferPhase) -> Unit): WorldTransferStats =
        NetworkAgentClient().use { client ->
            val network = client.ensureRunning()
            if (network.state != "READY" || network.ipv4.isBlank()) throw IOException("Встроенная сеть не готова")
            control.checkCancelled()
            run(client, client.worldStartReceive(repository, port, network.ipv4), progress, phase)
        }

    fun sendTcp(repository: Path, host: String, port: Int, progress: (Long, Long) -> Unit,
                phase: (WorldTransferPhase) -> Unit): WorldTransferStats = NetworkAgentClient().use { client ->
        client.ensureRunning()
        run(client, client.worldStartTcpSend(repository, host, port), progress, phase)
    }

    fun receiveTcp(repository: Path, host: String?, port: Int, progress: (Long, Long) -> Unit,
                   phase: (WorldTransferPhase) -> Unit): WorldTransferStats = NetworkAgentClient().use { client ->
        client.ensureRunning()
        run(client, client.worldStartTcpReceive(repository, port, host.orEmpty()), progress, phase, autoApprove = true)
    }

    fun sendIroh(repository: Path, profile: Path?, friend: String, relay: String?, progress: (Long, Long) -> Unit,
                 phase: (WorldTransferPhase) -> Unit): WorldTransferStats = NetworkAgentClient().use { client ->
        client.ensureRunning()
        run(client, client.worldStartIrohSend(repository, profile ?: IrohProfile.defaultDirectory(), friend, relay), progress, phase)
    }

    fun receiveIroh(repository: Path, profile: Path?, friend: String?, progress: (Long, Long) -> Unit,
                    phase: (WorldTransferPhase) -> Unit): WorldTransferStats = NetworkAgentClient().use { client ->
        client.ensureRunning()
        run(client, client.worldStartIrohReceive(repository, profile ?: IrohProfile.defaultDirectory(), friend), progress, phase,
            autoApprove = true)
    }

    fun local(operation: WorldLocalOperation): WorldOperationSnapshot = NetworkAgentClient().use { client ->
        client.ensureRunning()
        await(client, client.worldStartLocal(operation), { _, _ -> }, {})
    }

    private fun run(client: NetworkAgentClient, initial: WorldOperationSnapshot,
                    progress: (Long, Long) -> Unit, phase: (WorldTransferPhase) -> Unit,
                    autoApprove: Boolean = false): WorldTransferStats =
        await(client, initial, progress, phase, autoApprove).result ?: throw IOException("Нет результата передачи мира")

    private fun await(client: NetworkAgentClient, initial: WorldOperationSnapshot,
                    progress: (Long, Long) -> Unit, phase: (WorldTransferPhase) -> Unit,
                    autoApprove: Boolean = false): WorldOperationSnapshot {
        val cancellation = AutoCloseable { runCatching { client.worldCancel(initial.operationId) } }
        return control.resource(cancellation) {
            var state = initial
            var lastPhase = ""
            report("Операция агента: ${initial.operationId}")
            while (true) {
                control.checkCancelled()
                if (state.phase != lastPhase) {
                    lastPhase = state.phase
                    WorldTransferPhase.entries.firstOrNull { it.name == lastPhase }?.let(phase)
                    if (lastPhase == "LISTENING") report("Ожидание подключения")
                }
                progress(state.completedBytes, state.totalBytes)
                when (state.state) {
                    "SUCCEEDED" -> return@resource state
                    "CANCELLED" -> throw OperationCancelledException()
                    "FAILED" -> throw when (state.failureKind) {
                        "CONFLICT" -> WorldConflictException(state.conflictLocal.ifBlank { null }, state.conflictIncoming)
                        "PLAYER_CONFLICT" -> PlayerProfileConflictException(UUID.fromString(state.conflictOwner), UUID.fromString(state.conflictGuest))
                        "REJECTED" -> TransferRejectedException()
                        else -> IOException(state.error.ifBlank { "Ошибка передачи мира" })
                    }
                    "WAITING_APPROVAL" -> {
                        val incoming = state.incoming ?: throw IOException("Нет описания входящего мира")
                        report("Отправитель: ${state.peerId}; мир: ${incoming.worldId}; версия: ${incoming.versionId}; файлов: ${incoming.fileCount}; байт: ${incoming.totalBytes}")
                        if (!autoApprove) report("Принять мир? Введите yes для подтверждения:")
                        val accepted = autoApprove || readlnOrNull()?.trim()?.equals("yes", ignoreCase = true) == true
                        state = try { client.worldApprove(state.operationId, accepted) }
                            catch (error: IOException) {
                                client.worldStatus().takeIf { it.operationId == state.operationId && it.state != "WAITING_APPROVAL" }
                                    ?: throw error
                            }
                    }
                    else -> state = client.worldWatch(state.sequence)
                }
            }
            error("unreachable")
        }
    }
}
