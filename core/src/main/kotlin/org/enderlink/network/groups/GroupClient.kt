package org.enderlink.network.groups

import org.enderlink.network.iroh.IrohProfile
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Blocking HTTPS client. The caller owns the locked profile and its permanent signing ID. */
class GroupClient(private val baseUri: URI, private val http: HttpClient = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5)).build()) {
    init {
        require(baseUri.scheme == "https" || baseUri.scheme == "http" &&
            baseUri.host in setOf("localhost", "127.0.0.1", "::1")) { "Координатору нужен HTTPS" }
        require(baseUri.userInfo == null && baseUri.query == null && baseUri.fragment == null &&
            (baseUri.path.isNullOrEmpty() || baseUri.path == "/")) { "Некорректный адрес координатора" }
    }

    fun list(profile: IrohProfile): GroupResult = send(profile, GroupRequest.Operation.LIST)
    fun create(profile: IrohProfile, name: String): GroupResult = send(profile, GroupRequest.Operation.CREATE, name = name)
    fun invite(profile: IrohProfile, groupId: String, targetId: String): GroupResult =
        send(profile, GroupRequest.Operation.INVITE, groupId, targetId)
    fun accept(profile: IrohProfile, groupId: String): GroupResult = send(profile, GroupRequest.Operation.ACCEPT, groupId)
    fun leave(profile: IrohProfile, groupId: String): GroupResult = send(profile, GroupRequest.Operation.LEAVE, groupId)
    fun revoke(profile: IrohProfile, groupId: String, targetId: String): GroupResult =
        send(profile, GroupRequest.Operation.REVOKE, groupId, targetId)
    fun delete(profile: IrohProfile, groupId: String): GroupResult = send(profile, GroupRequest.Operation.DELETE, groupId)

    private fun send(profile: IrohProfile, operation: GroupRequest.Operation, groupId: String = "",
                     targetId: String = "", name: String = ""): GroupResult {
        val challenge = request("challenge", HttpRequest.BodyPublishers.noBody(), "GET", 32)
        if (challenge.size != 32) throw IOException("Координатор не выдал проверочный код")
        val payload = GroupProtocol.encode(GroupRequest(operation, challenge, profile.id, groupId, targetId, name))
        val signed = GroupProtocol.signed(payload, profile.signProof(payload))
        return GroupProtocol.decodeResult(request("groups", HttpRequest.BodyPublishers.ofByteArray(signed),
            "POST", GroupProtocol.MAX_RESPONSE))
    }

    private fun request(path: String, body: HttpRequest.BodyPublisher, method: String, limit: Int): ByteArray = try {
        val message = HttpRequest.newBuilder(baseUri.resolve(path)).timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/octet-stream").method(method, body).build()
        val response = http.send(message, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { input ->
            val bytes = input.readNBytes(limit + 1)
            if (bytes.size > limit) throw IOException("Слишком большой ответ координатора")
            if (response.statusCode() != 200) throw IOException("Координатор ответил ${response.statusCode()}: " +
                bytes.toString(Charsets.UTF_8).take(200))
            bytes
        }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Обращение к координатору прервано", e)
    }
}
