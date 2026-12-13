package org.enderlink.network.groups

import org.enderlink.network.iroh.IrohProfile
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration

/** Blocking HTTPS client. Profile overloads use the caller's lock; execute can sign briefly. */
data class SignedGroupRequest(val signerId: String, val bytes: ByteArray)

fun interface GroupSigner {
    fun sign(nonce: ByteArray, operation: GroupRequest.Operation, groupId: String,
             targetId: String, name: String): SignedGroupRequest
}

class GroupClient(private val baseUri: URI, private val http: HttpClient = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5)).build()) {
    private val transport = CoordinatorHttp(baseUri, http)

    fun list(profile: IrohProfile): GroupResult = send(profile, GroupRequest.Operation.LIST)
    fun create(profile: IrohProfile, name: String, password: String = ""): GroupResult =
        send(profile, GroupRequest.Operation.CREATE, name = name, password = password)
    fun join(profile: IrohProfile, groupId: String, password: String): GroupResult =
        send(profile, GroupRequest.Operation.JOIN, groupId, password = password)
    fun invite(profile: IrohProfile, groupId: String, targetId: String): GroupResult =
        send(profile, GroupRequest.Operation.INVITE, groupId, targetId)
    fun accept(profile: IrohProfile, groupId: String): GroupResult = send(profile, GroupRequest.Operation.ACCEPT, groupId)
    fun leave(profile: IrohProfile, groupId: String): GroupResult = send(profile, GroupRequest.Operation.LEAVE, groupId)
    fun revoke(profile: IrohProfile, groupId: String, targetId: String): GroupResult =
        send(profile, GroupRequest.Operation.REVOKE, groupId, targetId)
    fun delete(profile: IrohProfile, groupId: String): GroupResult = send(profile, GroupRequest.Operation.DELETE, groupId)

    private fun send(profile: IrohProfile, operation: GroupRequest.Operation, groupId: String = "",
                     targetId: String = "", name: String = "", password: String = ""): GroupResult {
        return execute(operation, groupId, targetId, name, GroupSigner { nonce, op, group, target, title ->
            val payload = GroupProtocol.encode(GroupRequest(op, nonce, profile.id, group, target, title, password))
            SignedGroupRequest(profile.id, GroupProtocol.signed(payload, profile.signProof(payload)))
        }).second
    }

    /** A signer can lock the profile only for the signature, then release it before the HTTP request. */
    fun execute(operation: GroupRequest.Operation, groupId: String = "", targetId: String = "",
                name: String = "", signer: GroupSigner): Pair<String, GroupResult> {
        val challenge = transport.request("challenge", HttpRequest.BodyPublishers.noBody(), "GET", 32)
        if (challenge.size != 32) throw IOException("Координатор не выдал проверочный код")
        val signed = signer.sign(challenge, operation, groupId, targetId, name)
        val result = GroupProtocol.decodeResult(transport.request("groups", HttpRequest.BodyPublishers.ofByteArray(signed.bytes),
            "POST", GroupProtocol.MAX_RESPONSE))
        return signed.signerId to result
    }
}
