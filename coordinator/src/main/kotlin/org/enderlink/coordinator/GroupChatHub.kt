package org.enderlink.coordinator

import org.enderlink.network.groups.GroupChatMessage
import org.enderlink.network.groups.GroupChatReceipt
import java.io.Closeable
import java.io.IOException
import java.util.UUID

/** Bounded, memory-only delivery to recently polling members. A send waits for client ACKs. */
internal class GroupChatHub(private val now: () -> Long) : Closeable {
    private val lock = Object()
    private data class Pending(val message: GroupChatMessage, val expected: Set<String>,
                               val acknowledged: MutableSet<String> = HashSet())
    private class Subscriber(var lastSeen: Long) {
        val pending = LinkedHashMap<String, Pending>()
    }
    private val subscribers = HashMap<String, Subscriber>()
    private val activePolls = HashSet<String>()
    private var closed = false

    fun poll(id: String, allowedGroups: Set<String>, acknowledged: List<String>): List<GroupChatMessage> = synchronized(lock) {
        requireOpen()
        if (!activePolls.add(id)) throw IOException("Опрос чата для этого ID уже выполняется")
        try {
            prune()
            val subscriber = subscribers[id] ?: run {
                if (subscribers.size >= MAX_SUBSCRIBERS) throw IOException("Слишком много участников чата")
                Subscriber(now()).also { subscribers[id] = it }
            }
            subscriber.lastSeen = now()
            acknowledged.forEach { messageId ->
                subscriber.pending.remove(messageId)?.let { pending -> pending.acknowledged += id }
            }
            subscriber.pending.entries.removeIf { it.value.message.groupId !in allowedGroups }
            lock.notifyAll()
            val deadline = System.nanoTime() + POLL_NANOS
            while (!closed && subscriber.pending.isEmpty()) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) break
                try { lock.wait((remaining / 1_000_000).coerceAtLeast(1)) }
                catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Ожидание чата прервано", error)
                }
            }
            requireOpen()
            subscriber.lastSeen = now()
            subscriber.pending.values.map(Pending::message).take(64)
        } finally { activePolls.remove(id) }
    }

    fun send(groupId: String, senderId: String, members: Set<String>, text: String): GroupChatReceipt = synchronized(lock) {
        requireOpen()
        prune()
        val current = now()
        val recipients = members.asSequence().filter { it != senderId }
            .mapNotNull { id -> subscribers[id]?.takeIf { current - it.lastSeen <= ACTIVE_MS }?.let { id to it } }.toList()
        if (recipients.isEmpty()) throw IOException("Нет активных получателей в группе")
        if (recipients.any { it.second.pending.size >= MAX_PENDING }) throw IOException("Очередь чата участника заполнена")
        val message = GroupChatMessage(UUID.randomUUID().toString(), groupId, senderId, text, current)
        val pending = Pending(message, recipients.map { it.first }.toSet())
        recipients.forEach { (_, subscriber) -> subscriber.pending[message.id] = pending }
        lock.notifyAll()
        val deadline = System.nanoTime() + SEND_NANOS
        try {
            while (!closed && pending.acknowledged.size < pending.expected.size) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) break
                try { lock.wait((remaining / 1_000_000).coerceAtLeast(1)) }
                catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Отправка чата прервана", error)
                }
            }
        } finally {
            recipients.forEach { (_, subscriber) -> subscriber.pending.remove(message.id) }
        }
        requireOpen()
        GroupChatReceipt(message.id, pending.acknowledged.size, pending.expected.size)
    }

    /** Called after membership changes so revoked members cannot receive pending messages. */
    fun reconcile(groupId: String, accepted: Set<String>) = synchronized(lock) {
        subscribers.forEach { (id, subscriber) ->
            if (id !in accepted) subscriber.pending.entries.removeIf { it.value.message.groupId == groupId }
        }
        lock.notifyAll()
    }

    private fun prune() {
        val current = now()
        subscribers.entries.removeIf { current - it.value.lastSeen > STALE_MS }
    }

    private fun requireOpen() { if (closed) throw IOException("Чат остановлен") }

    override fun close() = synchronized(lock) {
        closed = true
        subscribers.clear()
        activePolls.clear()
        lock.notifyAll()
    }

    companion object {
        private const val MAX_SUBSCRIBERS = 512
        private const val MAX_PENDING = 16
        private const val ACTIVE_MS = 5_000L
        private const val STALE_MS = 10_000L
        private const val POLL_NANOS = 3_000_000_000L
        private const val SEND_NANOS = 7_000_000_000L
    }
}
