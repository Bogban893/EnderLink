package org.enderlink.network.groups

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration

/** Signs after a one-use challenge; the signer may release its profile before HTTP long-polling. */
fun interface GroupChatSigner {
    fun sign(nonce: ByteArray, operation: GroupChatRequest.Operation, groupId: String,
             text: String, acknowledged: List<String>): ByteArray
}

class GroupChatClient(baseUri: URI, private val signer: GroupChatSigner,
                      http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
    private val transport = CoordinatorHttp(baseUri, http)

    fun send(groupId: String, text: String): GroupChatReceipt =
        GroupChatProtocol.decodeReceipt(request(GroupChatRequest.Operation.SEND, groupId, text, emptyList()))

    fun poll(acknowledged: List<String> = emptyList()): List<GroupChatMessage> =
        GroupChatProtocol.decodeMessages(request(GroupChatRequest.Operation.POLL, "", "", acknowledged))

    private fun request(operation: GroupChatRequest.Operation, groupId: String,
                        text: String, acknowledged: List<String>): ByteArray {
        val challenge = transport.request("challenge", HttpRequest.BodyPublishers.noBody(), "GET", 32)
        if (challenge.size != 32) throw IOException("Координатор не выдал проверочный код")
        val signed = signer.sign(challenge, operation, groupId, text, acknowledged)
        if (signed.size > GroupChatProtocol.MAX_REQUEST + 69) throw IOException("Слишком большой запрос чата")
        return transport.request("chat", HttpRequest.BodyPublishers.ofByteArray(signed), "POST",
            GroupChatProtocol.MAX_RESPONSE)
    }
}
