package org.enderlink.network.groups

import java.io.IOException
import java.nio.ByteBuffer
import kotlin.test.*

class GroupProtocolTest {
    private val id = "a".repeat(64)
    private val group = "00000000-0000-0000-0000-000000000001"

    @Test
    fun `legacy requests keep ELG2 and passwords require ELG3`() {
        val legacy = GroupRequest(GroupRequest.Operation.CREATE, ByteArray(32), id, name = "Friends")
        val bytes = GroupProtocol.encode(legacy)
        assertEquals(0x454c4732, ByteBuffer.wrap(bytes).int)
        assertEquals("", GroupProtocol.decode(bytes).password)
        val protected = legacy.copy(password = "пароль сети")
        val encoded = GroupProtocol.encode(protected)
        assertEquals(0x454c4733, ByteBuffer.wrap(encoded).int)
        assertEquals(protected.password, GroupProtocol.decode(encoded).password)
        assertFalse(protected.toString().contains(protected.password))
        val join = GroupRequest(GroupRequest.Operation.JOIN, ByteArray(32), id, group, password = "secret")
        assertEquals(join.operation, GroupProtocol.decode(GroupProtocol.encode(join)).operation)
        val malformed = GroupProtocol.encode(join).also { ByteBuffer.wrap(it).putInt(0x454c4732) }
        assertFailsWith<IOException> { GroupProtocol.decode(malformed) }
    }

    @Test
    fun `password and request bounds reject malformed commands`() {
        val join = GroupRequest(GroupRequest.Operation.JOIN, ByteArray(32), id, group, password = "secret")
        for (password in listOf("", "x".repeat(129), "line\nbreak"))
            assertFailsWith<IOException> { GroupProtocol.encode(join.copy(password = password)) }
        assertFailsWith<IOException> { GroupProtocol.encode(join.copy(operation = GroupRequest.Operation.LEAVE)) }
        val bytes = GroupProtocol.encode(join)
        assertFailsWith<IOException> { GroupProtocol.decode(bytes + byteArrayOf(1)) }
        assertFailsWith<IOException> { GroupProtocol.decode(ByteArray(GroupProtocol.MAX_REQUEST + 1)) }
    }
}
