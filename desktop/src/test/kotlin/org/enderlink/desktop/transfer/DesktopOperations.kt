package org.enderlink.desktop.transfer

import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.minecraft.MinecraftSaves
import org.enderlink.network.connection.Endpoint
import org.enderlink.network.tcp.TcpConnection
import org.enderlink.network.tcp.TcpListener
import org.enderlink.world.WorldRepository
import org.enderlink.world.WorldManifest
import org.enderlink.worldtransfer.WorldTransfer
import org.enderlink.worldtransfer.WorldTransferPhase
import org.enderlink.worldtransfer.WorldTransferStats
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID

/** Keeps the current socket or listener closeable so a waiting receive can be cancelled. */
class DesktopOperations {
    private val active = AtomicReference<AutoCloseable?>()
    @Volatile private var cancelled = false
    val wasCancelled: Boolean get() = cancelled

    fun begin() { cancelled = false }

    fun cancel() {
        cancelled = true
        runCatching { active.getAndSet(null)?.close() }
    }

    fun send(
        repository: WorldRepository, source: Path?, target: TransferTarget,
        message: (String) -> Unit, progress: (Long, Long) -> Unit,
        owner: UUID? = null,
        guest: UUID? = null,
        savesDirectory: Path? = null,
    ): WorldTransferStats {
        publish(repository, source, message, owner, guest, savesDirectory)
        checkActive()
        return withConnection(target, receiving = false, message) { connection ->
            WorldTransfer.send(repository, connection, progress) {
                message(phaseText(it))
                if (it == WorldTransferPhase.OBJECTS) connection.readTimeoutMs = 300_000
            }
        }
    }

    fun publish(repository: WorldRepository, source: Path?, message: (String) -> Unit,
                owner: UUID? = null, guest: UUID? = null, savesDirectory: Path? = null) {
        if (source != null || owner != null && guest != null) {
            message(messages.text("transfer.publishing"))
            try {
                if (source != null) {
                    MinecraftSaves.publish(repository, source, savesDirectory, owner, guest)
                } else {
                    MinecraftSaves.requireClosed(repository.workingDirectory)
                    repository.preparePublishedLanOwner(requireNotNull(owner), requireNotNull(guest))
                }
            }
            catch (error: IOException) { throw WorldPublicationException(error) }
        }
    }

    fun receive(
        repository: WorldRepository, target: TransferTarget,
        message: (String) -> Unit, progress: (Long, Long) -> Unit,
        approve: (WorldManifest) -> Boolean = { true },
    ): WorldTransferStats {
        return withConnection(target, receiving = true, message) { connection ->
            WorldTransfer.receive(repository, connection, progress, approve) { message(phaseText(it)) }
        }
    }

    private fun <T> withConnection(
        target: TransferTarget, receiving: Boolean, message: (String) -> Unit, action: (TcpConnection) -> T,
    ): T {
        require(target.port in 1..65535) { messages.text("transfer.port.invalid") }
        if (receiving) {
            return TcpListener.open(target.port).use { listener ->
                track(listener)
                message(messages.text("transfer.waiting", listener.port.toString()))
                listener.accept().use { connection ->
                    track(connection)
                    connection.readTimeoutMs = 300_000
                    action(connection)
                }
            }
        }
        require(target.host.isNotBlank()) { messages.text("transfer.recipientAddress.required") }
        message(messages.text("transfer.connecting", target.host, target.port.toString()))
        return TcpConnection.connect(Endpoint(target.host, target.port)).use { connection ->
            track(connection)
            connection.readTimeoutMs = 60_000
            action(connection)
        }
    }

    private fun track(resource: AutoCloseable) {
        if (cancelled) { resource.close(); throw InterruptedException(messages.text("status.cancelled")) }
        active.set(resource)
        if (cancelled && active.compareAndSet(resource, null)) {
            resource.close()
            throw InterruptedException(messages.text("status.cancelled"))
        }
    }

    private fun checkActive() { if (cancelled) throw InterruptedException(messages.text("status.cancelled")) }

    private fun phaseText(phase: WorldTransferPhase): String = when (phase) {
        WorldTransferPhase.MANIFEST -> messages.text("transfer.manifest")
        WorldTransferPhase.READINESS -> messages.text("transfer.readiness")
        WorldTransferPhase.OBJECTS -> messages.text("transfer.objects")
        WorldTransferPhase.ACTIVATION -> messages.text("transfer.activation")
        WorldTransferPhase.CONFIRMATION -> messages.text("transfer.confirmation")
    }
}
