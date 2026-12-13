package org.enderlink.coordinator

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.enderlink.network.discovery.DiscoveryProtocol
import org.enderlink.network.discovery.DiscoveryRecord
import org.enderlink.network.discovery.DiscoveryRequest
import org.enderlink.network.discovery.DiscoveryResult
import org.enderlink.network.discovery.Presence
import org.enderlink.network.groups.GroupProtocol
import org.enderlink.network.groups.GroupRequest
import org.enderlink.network.groups.GroupResult
import org.enderlink.network.groups.GroupView
import org.enderlink.network.groups.EnrollmentProtocol
import org.enderlink.network.groups.GroupChatProtocol
import org.enderlink.network.groups.GroupChatRequest
import org.enderlink.network.groups.NavigatorConfiguration
import org.enderlink.network.groups.NavigatorProtocol
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** Ephemeral directory. TLS termination belongs to the reverse proxy on the public host. */
class CoordinatorService private constructor(
    private val server: HttpServer,
    private val now: () -> Long,
    private val groups: GroupDirectory?,
    private val enrollmentProvider: EnrollmentProvider?,
    configuration: NavigatorConfiguration?,
) : AutoCloseable {
    private val random = SecureRandom()
    private val challenges = ConcurrentHashMap<String, Long>()
    private val records = ConcurrentHashMap<String, DiscoveryRecord>()
    private val enrollments = ConcurrentHashMap<String, MutableList<Long>>()
    private val groupCreations = ConcurrentHashMap<String, MutableList<Long>>()
    private val groupJoins = ConcurrentHashMap<String, MutableList<Long>>()
    private val passwordSlots = Semaphore(4)
    private val chat = GroupChatHub(now)
    private val chatSlots = Semaphore(512)
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "enderlink-coordinator").apply { isDaemon = true }
    }
    val port: Int get() = server.address.port

    init {
        server.executor = workers
        if (configuration != null) {
            val encoded = NavigatorProtocol.encode(configuration)
            server.createContext("/network-config") { exchange -> handle(exchange) {
                requireMethod(exchange, "GET")
                reply(exchange, 200, encoded)
            } }
        }
        server.createContext("/health") { exchange -> handle(exchange) {
            requireMethod(exchange, "GET")
            reply(exchange, 200, "ok".toByteArray(Charsets.UTF_8))
        } }
        server.createContext("/challenge") { exchange -> handle(exchange) {
            requireMethod(exchange, "GET")
            val current = now()
            challenges.entries.removeIf { it.value < current }
            if (challenges.size >= 10_000) throw ServiceError(503, "Слишком много запросов")
            val nonce = ByteArray(32).also(random::nextBytes)
            challenges[Base64.getEncoder().encodeToString(nonce)] = current + 30_000
            reply(exchange, 200, nonce)
        } }
        server.createContext("/register") { exchange -> handle(exchange) {
            requireMethod(exchange, "POST")
            val request = authenticated(exchange, DiscoveryRequest.Operation.REGISTER)
            val current = now()
            // Keep recent offline state, but never let old IDs permanently fill the directory.
            records.entries.removeIf { current - it.value.lastSeenMs > 24 * 60 * 60 * 1_000L }
            if (records.size >= 10_000 && !records.containsKey(request.signerId)) throw ServiceError(503, "Каталог заполнен")
            records[request.signerId] = DiscoveryRecord(request.signerId, request.relay,
                request.directAddresses, request.allowedIds, request.ready, current)
            reply(exchange, 200, byteArrayOf())
        } }
        server.createContext("/lookup") { exchange -> handle(exchange) {
            requireMethod(exchange, "POST")
            val request = authenticated(exchange, DiscoveryRequest.Operation.LOOKUP)
            val current = now()
            val requester = records[request.signerId]
            if (requester == null || current - requester.lastSeenMs > 60_000) throw ServiceError(401, "Сначала зарегистрируйтесь")
            val target = records[request.targetId]
            val result = when {
                target == null || request.signerId !in target.allowedIds -> DiscoveryResult(Presence.UNKNOWN, null)
                current - target.lastSeenMs > 60_000 -> DiscoveryResult(Presence.OFFLINE,
                    target.copy(relay = null, directAddresses = emptyList(), ready = false, allowedIds = emptySet()))
                else -> DiscoveryResult(Presence.ONLINE, target.copy(allowedIds = emptySet()))
            }
            reply(exchange, 200, DiscoveryProtocol.encodeResult(result))
        } }
        if (groups != null) server.createContext("/groups") { exchange -> handle(exchange) {
            requireMethod(exchange, "POST")
            val body = exchange.requestBody.use { it.readNBytes(GroupProtocol.MAX_REQUEST + 69) }
            val request = GroupProtocol.verifySigned(body)
            consumeChallenge(request.nonce)
            try {
                if (request.operation !in setOf(GroupRequest.Operation.LEAVE,
                        GroupRequest.Operation.REVOKE, GroupRequest.Operation.DELETE))
                    groups.ensurePolicyPublished()
                when (request.operation) {
                    GroupRequest.Operation.LIST -> Unit
                    GroupRequest.Operation.CREATE -> {
                        reserveGroupCreation(request.signerId)
                        groups.create(request.signerId, request.name, request.password)
                    }
                    GroupRequest.Operation.JOIN -> {
                        reserveGroupJoin(request.signerId)
                        if (!passwordSlots.tryAcquire()) throw ServiceError(503, "Сеть занята; повторите вступление позже")
                        try { groups.join(request.signerId, request.groupId, request.password) }
                        finally { passwordSlots.release() }
                    }
                    GroupRequest.Operation.INVITE -> groups.invite(request.signerId, request.groupId, request.targetId)
                    GroupRequest.Operation.ACCEPT -> groups.accept(request.signerId, request.groupId)
                    GroupRequest.Operation.LEAVE -> groups.leave(request.signerId, request.groupId)
                    GroupRequest.Operation.REVOKE -> groups.revoke(request.signerId, request.groupId, request.targetId)
                    GroupRequest.Operation.DELETE -> groups.delete(request.signerId, request.groupId)
                }
                if (request.operation in setOf(GroupRequest.Operation.LEAVE, GroupRequest.Operation.REVOKE,
                        GroupRequest.Operation.DELETE)) {
                    val members = groups.snapshot().firstOrNull { it.id == request.groupId }?.members.orEmpty()
                    chat.reconcile(request.groupId, members)
                }
                val views = groups.groupsFor(request.signerId).map { group ->
                    val accepted = request.signerId in group.members
                    GroupView(group.id, group.name, group.ownerId, accepted,
                        if (accepted) group.members else emptySet(),
                        if (request.signerId == group.ownerId) group.invited else emptySet())
                }
                reply(exchange, 200, GroupProtocol.encodeResult(GroupResult(views, groups.allowedPeers(request.signerId))))
            } catch (e: GroupPolicyUnavailable) { throw ServiceError(503, e.message ?: "Сеть временно недоступна") }
            catch (e: ServiceError) { throw e }
            catch (e: IOException) { throw ServiceError(400, e.message ?: "Ошибка группы") }
        } }
        if (groups != null) server.createContext("/chat") { exchange -> handle(exchange) {
            requireMethod(exchange, "POST")
            if (!chatSlots.tryAcquire()) throw ServiceError(503, "Чат перегружен")
            try {
                val body = exchange.requestBody.use { it.readNBytes(GroupChatProtocol.MAX_REQUEST + 69) }
                val request = GroupChatProtocol.verifySigned(body)
                consumeChallenge(request.nonce)
                when (request.operation) {
                    GroupChatRequest.Operation.SEND -> {
                        val group = groups.groupsFor(request.signerId).firstOrNull {
                            it.id == request.groupId && request.signerId in it.members
                        } ?: throw ServiceError(403, "Нет доступа к чату группы")
                        val receipt = try { chat.send(group.id, request.signerId, group.members, request.text) }
                            catch (error: IOException) { throw ServiceError(409, error.message ?: "Доставка не подтверждена") }
                        reply(exchange, 200, GroupChatProtocol.encodeReceipt(receipt))
                    }
                    GroupChatRequest.Operation.POLL -> {
                        val allowed = groups.groupsFor(request.signerId).filter { request.signerId in it.members }
                            .map(GroupRecord::id).toSet()
                        if (allowed.isEmpty()) throw ServiceError(403, "Сначала вступите в группу")
                        val messages = chat.poll(request.signerId, allowed, request.acknowledged)
                        val current = groups.groupsFor(request.signerId).filter { request.signerId in it.members }
                            .map(GroupRecord::id).toSet()
                        reply(exchange, 200, GroupChatProtocol.encodeMessages(messages.filter { it.groupId in current }))
                    }
                }
            } finally { chatSlots.release() }
        } }
        if (groups != null && enrollmentProvider != null) server.createContext("/enroll") { exchange -> handle(exchange) {
            requireMethod(exchange, "POST")
            val body = exchange.requestBody.use { it.readNBytes(EnrollmentProtocol.MAX_REQUEST + 69) }
            val request = EnrollmentProtocol.verifySigned(body)
            consumeChallenge(request.nonce)
            try {
                groups.ensurePolicyPublished()
                if (groups.groupsFor(request.signerId).none { request.signerId in it.members })
                    throw ServiceError(403, "Сначала примите приглашение в группу")
                reserveEnrollment(request.signerId)
                val key = enrollmentProvider.issueKey(request.signerId)
                reply(exchange, 200, EnrollmentProtocol.encodeKey(key))
            } catch (e: GroupPolicyUnavailable) { throw ServiceError(503, e.message ?: "Сеть временно недоступна") }
            catch (e: ServiceError) { throw e }
            catch (_: Exception) { throw ServiceError(503, "Не удалось выдать ключ регистрации") }
        } }
    }

    fun start() = server.start()

    private fun authenticated(exchange: HttpExchange, operation: DiscoveryRequest.Operation): DiscoveryRequest {
        val body = exchange.requestBody.use { it.readNBytes(DiscoveryProtocol.MAX_BODY + 69) }
        val (payload, signature) = DiscoveryProtocol.decodeSigned(body)
        val request = DiscoveryProtocol.verify(payload, signature)
        if (request.operation != operation) throw ServiceError(400, "Неверная операция")
        consumeChallenge(request.nonce)
        return request
    }

    private fun consumeChallenge(nonce: ByteArray) {
        val token = Base64.getEncoder().encodeToString(nonce)
        val expires = challenges.remove(token) ?: throw ServiceError(401, "Неизвестный проверочный код")
        if (expires < now()) throw ServiceError(401, "Проверочный код истёк")
    }

    /** Bounded issue rate even when a caller creates many signed IDs and groups. */
    @Synchronized private fun reserveEnrollment(id: String) {
        val current = now()
        enrollments.values.forEach { times -> times.removeIf { it <= current - 3_600_000 } }
        enrollments.entries.removeIf { it.value.isEmpty() }
        if (enrollments.values.sumOf(MutableList<Long>::size) >= 300 ||
            (enrollments[id]?.size ?: 0) >= 3) throw ServiceError(429, "Слишком много запросов регистрации")
        enrollments.computeIfAbsent(id) { mutableListOf() }.add(current)
    }

    /** Limits a forged-ID flood before it can exhaust the durable group directory. */
    @Synchronized private fun reserveGroupCreation(id: String) {
        val current = now()
        groupCreations.values.forEach { times -> times.removeIf { it <= current - 3_600_000 } }
        groupCreations.entries.removeIf { it.value.isEmpty() }
        if (groupCreations.values.sumOf(MutableList<Long>::size) >= 300 ||
            (groupCreations[id]?.size ?: 0) >= 10)
            throw ServiceError(429, "Слишком много новых групп; попробуйте позже")
        groupCreations.computeIfAbsent(id) { mutableListOf() }.add(current)
    }

    /** Bound password guesses and KDF work even if an attacker generates new signed identities. */
    @Synchronized private fun reserveGroupJoin(id: String) {
        val current = now()
        groupJoins.values.forEach { times -> times.removeIf { it <= current - 60_000 } }
        groupJoins.entries.removeIf { it.value.isEmpty() }
        if (groupJoins.values.sumOf(MutableList<Long>::size) >= 120 || (groupJoins[id]?.size ?: 0) >= 10)
            throw ServiceError(429, "Слишком много попыток вступления; повторите через минуту")
        groupJoins.computeIfAbsent(id) { mutableListOf() }.add(current)
    }

    private fun handle(exchange: HttpExchange, action: () -> Unit) {
        try {
            if (exchange.requestURI.rawQuery != null || exchange.requestURI.path !in setOf("/health", "/network-config", "/challenge", "/register", "/lookup", "/groups", "/enroll", "/chat"))
                throw ServiceError(404, "Не найдено")
            action()
        } catch (error: ServiceError) { reply(exchange, error.status, error.message.toByteArray(Charsets.UTF_8)) }
        catch (_: Exception) { reply(exchange, 400, "Некорректный запрос".toByteArray(Charsets.UTF_8)) }
        finally { exchange.close() }
    }

    private fun requireMethod(exchange: HttpExchange, method: String) {
        if (exchange.requestMethod != method) throw ServiceError(405, "Метод не поддерживается")
    }

    private fun reply(exchange: HttpExchange, status: Int, body: ByteArray) {
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("Content-Type", "application/octet-stream")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    override fun close() {
        server.stop(0)
        chat.close()
        workers.shutdownNow()
        groups?.close()
    }

    companion object {
        fun open(host: String = "127.0.0.1", port: Int = 0, now: () -> Long = System::currentTimeMillis,
                 groupsPath: Path? = null, policyPublisher: GroupPolicyPublisher? = null,
                 enrollmentProvider: EnrollmentProvider? = null,
                 configuration: NavigatorConfiguration? = null): CoordinatorService {
            require(port in 0..65535)
            require(enrollmentProvider == null || groupsPath != null && policyPublisher != null) {
                "Регистрация требует группы и действующую публикацию правил Headscale"
            }
            configuration?.let { NavigatorProtocol.encode(it) }
            val groups = groupsPath?.let { GroupDirectory(it, policyPublisher) }
            try {
                val server = HttpServer.create(InetSocketAddress(host, port), 32)
                return CoordinatorService(server, now, groups, enrollmentProvider, configuration)
            } catch (e: Exception) { groups?.close(); throw e }
        }
    }
}

private class ServiceError(val status: Int, override val message: String) : IOException(message)
