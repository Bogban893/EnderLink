package org.enderlink.network.groups

import java.io.IOException
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EnrollmentProtocolTest {
    @Test
    fun `versioned key response rejects oversized and malformed data`() {
        val encoded = EnrollmentProtocol.encodeKey("tskey-auth-example")
        assertEquals("tskey-auth-example", EnrollmentProtocol.decodeKey(encoded))
        assertFailsWith<IOException> { EnrollmentProtocol.decodeKey(encoded.copyOfRange(1, encoded.size)) }
        assertFailsWith<IOException> { EnrollmentProtocol.decodeKey(encoded + byteArrayOf(0)) }
        assertFailsWith<IOException> { EnrollmentProtocol.decodeKey(ByteArray(EnrollmentProtocol.MAX_RESPONSE + 1)) }
        assertFailsWith<IOException> { EnrollmentProtocol.encodeKey("bad\nkey") }
    }

    @Test
    fun `remote enrollment requires HTTPS`() {
        assertFailsWith<IllegalArgumentException> { EnrollmentClient(URI("http://example.com/")) }
        assertFailsWith<IllegalArgumentException> { EnrollmentClient(URI("https://user@example.com/")) }
    }
}
