package org.enderlink.agent.network

import org.enderlink.network.groups.GroupChatClient
import org.enderlink.network.groups.GroupChatMessage
import org.enderlink.network.groups.GroupChatReceipt
import org.enderlink.network.groups.GroupChatSigner
import org.enderlink.network.groups.CoordinatorTls
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.util.concurrent.TimeUnit

data class NetworkChatSnapshot(val sequence: Long, val server: String,
                               val messages: List<GroupChatMessage>, val error: String)
data class NetworkChatSendResult(val server: String, val receipt: GroupChatReceipt)

/** One in-memory chat stream for every local UI, polling all accepted groups together. */
internal class NetworkChatService(private val signer: GroupChatSigner, private val ownId: () -> String) : Closeable {
    private val lock = Object()
    private val messages = ArrayDeque<GroupChatMessage>()
    private val seen = HashSet<String>()
    private var sequence = 0L
    private var server = ""
    private var caFile = ""
    private var error = ""
    private var acknowledged = emptyList<String>()
    private var started = false
    private var closed = false
    private var worker: Thread? = null

    fun selectServer(url: String, ca: String) = synchronized(lock) {
        if (server == url && caFile == ca) return@synchronized
        server = url
        caFile = ca
        messages.clear(); seen.clear(); acknowledged = emptyList(); error = ""
        changed()
    }

    fun snapshot(): NetworkChatSnapshot = synchronized(lock) { start(); snapshotLocked() }

    fun watch(after: Long): NetworkChatSnapshot = synchronized(lock) {
        start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (sequence <= after && !closed) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            try { lock.wait(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)) }
            catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw IOException("Ожидание чата прервано", e) }
        }
        snapshotLocked()
    }

    fun send(groupId: String, text: String): NetworkChatSendResult {
        val target = synchronized(lock) {
            start()
            server.takeIf(String::isNotBlank)?.let { it to caFile }
                ?: throw IOException("Укажите координатор групп в настройках сети")
        }
        val senderId = ownId()
        val receipt = CoordinatorTls.client(target.second).use { http ->
            GroupChatClient(URI(target.first), signer, http).send(groupId, text)
        }
        if (receipt.delivered == 0) throw IOException("Доставка сообщения не подтверждена ни одним участником")
        synchronized(lock) {
            if (!closed && server == target.first && caFile == target.second)
                append(GroupChatMessage(receipt.id, groupId, senderId, text, System.currentTimeMillis()))
        }
        return NetworkChatSendResult(target.first, receipt)
    }

    private fun start() {
        if (closed) throw IOException("Чат остановлен")
        if (started) return
        started = true
        worker = Thread(::run, "enderlink-group-chat").apply { isDaemon = true; start() }
    }

    private fun run() {
        var clientUrl = ""
        var clientCa = ""
        var client: GroupChatClient? = null
        var http: HttpClient? = null
        try {
            while (true) {
                val target: String
                val ca: String
                val ack: List<String>
                synchronized(lock) {
                    if (closed) return
                    target = server
                    ca = caFile
                    ack = acknowledged
                    if (target.isBlank()) {
                        try { lock.wait(1000) } catch (_: InterruptedException) { if (closed) return }
                        continue
                    }
                }
                try {
                    if (clientUrl != target || clientCa != ca) {
                        http?.close()
                        http = CoordinatorTls.client(ca)
                        client = GroupChatClient(URI(target), signer, http)
                        clientUrl = target
                        clientCa = ca
                    }
                    val received = (client ?: throw IOException("Клиент чата не создан")).poll(ack)
                    synchronized(lock) {
                        if (closed) return
                        if (server == target && caFile == ca) {
                            acknowledged = received.map(GroupChatMessage::id)
                            received.forEach(::append)
                            if (error.isNotEmpty()) { error = ""; changed() }
                        }
                    }
                } catch (failure: Exception) {
                    synchronized(lock) {
                        if (closed) return
                        if (server == target && caFile == ca) {
                            val detail = failure.message ?: "Нет связи с координатором чата"
                            val shown = if (detail.contains("Сначала вступите в группу")) "" else detail
                            if (error != shown) { error = shown; changed() }
                        }
                        try { lock.wait(if (failure.message.orEmpty().contains("Сначала вступите в группу")) 3000 else 1000) }
                        catch (_: InterruptedException) { if (closed) return }
                    }
                }
            }
        } finally { http?.close() }
    }

    private fun append(message: GroupChatMessage) {
        if (!seen.add(message.id)) return
        messages.addLast(message)
        if (messages.size > 200) seen.remove(messages.removeFirst().id)
        changed()
    }

    private fun changed() { sequence++; lock.notifyAll() }
    private fun snapshotLocked() = NetworkChatSnapshot(sequence, server, messages.toList(), error)

    override fun close() {
        val thread = synchronized(lock) {
            if (closed) return
            closed = true; changed(); worker
        }
        thread?.interrupt()
        try { thread?.join(5000) } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); throw IOException("Остановка чата прервана", e)
        }
        if (thread?.isAlive == true) throw IOException("Поток группового чата не остановился")
    }
}
