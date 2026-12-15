package org.enderlink.agent.network

import org.enderlink.network.groups.GroupClient
import org.enderlink.network.groups.GroupSigner
import org.enderlink.network.groups.SignedGroupRequest
import org.enderlink.network.groups.GroupRequest
import org.enderlink.network.groups.GroupResult
import org.enderlink.network.groups.GroupProtocol
import org.enderlink.network.groups.GroupChatProtocol
import org.enderlink.network.groups.GroupChatRequest
import org.enderlink.network.groups.CoordinatorTls
import org.enderlink.network.iroh.IrohProfile
import java.io.IOException
import java.net.URI
import java.nio.file.Path

data class NetworkGroupsSnapshot(val server: String, val ownId: String, val result: GroupResult)

/** Signed group operations use the same permanent identity as network enrollment. */
internal class NetworkGroups(private val profileDirectory: Path = IrohProfile.defaultDirectory()) {
    private val profileMutex = Object()
    fun <T> withProfileLock(action: () -> T): T = synchronized(profileMutex) { action() }
    fun ownId(): String = withProfileLock { IrohProfile.open(profileDirectory).use { it.id } }

    fun signWorld(payload: ByteArray): ByteArray = withProfileLock {
        IrohProfile.open(profileDirectory).use { it.signProof(payload) }
    }

    /** Opens the profile only while signing, never during a chat long-poll. */
    fun signChat(nonce: ByteArray, operation: GroupChatRequest.Operation, groupId: String,
                 text: String, acknowledged: List<String>): ByteArray = withProfileLock {
        IrohProfile.open(profileDirectory).use { profile ->
            val payload = GroupChatProtocol.encode(GroupChatRequest(operation, nonce, profile.id, groupId, text, acknowledged))
            GroupChatProtocol.signed(payload, profile.signProof(payload))
        }
    }

    fun execute(server: String, caFile: String, operation: GroupRequest.Operation, groupId: String, targetId: String,
                name: String, password: String = ""): NetworkGroupsSnapshot {
        if (server.isBlank()) throw IOException("Укажите координатор групп в настройках сети")
        val valid = when (operation) {
            GroupRequest.Operation.LIST -> groupId.isEmpty() && targetId.isEmpty() && name.isEmpty()
            GroupRequest.Operation.CREATE -> groupId.isEmpty() && targetId.isEmpty() && name.isNotEmpty()
            GroupRequest.Operation.INVITE, GroupRequest.Operation.REVOKE -> groupId.isNotEmpty() && targetId.isNotEmpty() && name.isEmpty()
            else -> groupId.isNotEmpty() && targetId.isEmpty() && name.isEmpty()
        }
        if (!valid) throw IOException("Проверьте параметры операции групп")
        try {
            return CoordinatorTls.client(caFile).use { http ->
                val client = GroupClient(URI(server), http)
                val (ownId, result) = client.execute(operation, groupId, targetId, name,
                    GroupSigner { nonce, op, group, target, title -> withProfileLock {
                        IrohProfile.open(profileDirectory).use { profile ->
                            val payload = GroupProtocol.encode(
                                GroupRequest(op, nonce, profile.id, group, target, title, password))
                            SignedGroupRequest(profile.id,
                                GroupProtocol.signed(payload, profile.signProof(payload)))
                        }
                    } })
                NetworkGroupsSnapshot(server, ownId, result)
            }
        } catch (error: IllegalArgumentException) {
            throw IOException(error.message ?: "Некорректный запрос групп", error)
        }
    }
}
