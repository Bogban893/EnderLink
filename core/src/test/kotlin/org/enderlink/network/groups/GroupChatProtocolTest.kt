package org.enderlink.network.groups

import org.enderlink.network.iroh.IrohProfile
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GroupChatProtocolTest {
    @TempDir lateinit var root: Path

    @Test
    fun `signed request binds group sender and text and rejects invalid fields`() {
        IrohProfile.open(root.resolve("profile")).use { profile ->
            val group = UUID.randomUUID().toString()
            val request = GroupChatRequest(GroupChatRequest.Operation.SEND, ByteArray(32) { it.toByte() },
                profile.id, group, "hello")
            val payload = GroupChatProtocol.encode(request)
            val decoded = GroupChatProtocol.verifySigned(GroupChatProtocol.signed(payload, profile.signProof(payload)))
            assertEquals(request.groupId, decoded.groupId)
            assertEquals(request.signerId, decoded.signerId)
            assertEquals(request.text, decoded.text)
            assertContentEquals(request.nonce, decoded.nonce)
            assertFailsWith<IOException> { GroupChatProtocol.encode(request.copy(text = "line\nbreak")) }
            assertFailsWith<IOException> { GroupChatProtocol.encode(request.copy(text = "x".repeat(1001))) }
            assertFailsWith<IOException> { GroupChatProtocol.encode(request.copy(groupId = "../other")) }
            assertFailsWith<IOException> { GroupChatProtocol.verifySigned(
                GroupChatProtocol.signed(payload, ByteArray(64))) }
        }
    }

    @Test
    fun `response rejects duplicate messages and malformed acknowledgement counts`() {
        IrohProfile.open(root.resolve("profile")).use { profile ->
            val message = GroupChatMessage(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                profile.id, "hello", 123)
            assertEquals(listOf(message), GroupChatProtocol.decodeMessages(GroupChatProtocol.encodeMessages(listOf(message))))
            assertFailsWith<IOException> { GroupChatProtocol.decodeMessages(
                GroupChatProtocol.encodeMessages(listOf(message, message))) }
            assertFailsWith<IOException> { GroupChatProtocol.encodeReceipt(GroupChatReceipt(message.id, 2, 1)) }
            assertFailsWith<IOException> { GroupChatProtocol.encode(GroupChatRequest(
                GroupChatRequest.Operation.POLL, ByteArray(32), profile.id,
                acknowledged = listOf(message.id, message.id))) }
        }
    }
}
