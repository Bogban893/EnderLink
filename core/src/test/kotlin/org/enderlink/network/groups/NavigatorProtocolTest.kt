package org.enderlink.network.groups

import java.io.IOException
import kotlin.test.*

class NavigatorProtocolTest {
    @Test
    fun `navigator configuration is bounded versioned and restricts network routes`() {
        val config = NavigatorConfiguration("https://network.example:8443", "100.100.0.0/16")
        assertEquals(config, NavigatorProtocol.decode(NavigatorProtocol.encode(config)))
        for (address in listOf("http://network.example", "https://user:password@network.example", "https://network.example/path", "https://network.example?key=secret", "https://network.example:0"))
            assertFailsWith<IOException> { NavigatorProtocol.encode(config.copy(controlUrl = address)) }
        for (prefix in listOf("0.0.0.0/0", "192.168.0.0/24", "100.120.0.1/24", "100.120.00.0/24", "100.120.0.0/31"))
            assertFailsWith<IOException> { NavigatorProtocol.encode(config.copy(ipv4Prefix = prefix)) }
        val encoded = NavigatorProtocol.encode(config)
        assertFailsWith<IOException> { NavigatorProtocol.decode(encoded + byteArrayOf(0)) }
        assertFailsWith<IOException> { NavigatorProtocol.decode(encoded.also { it[4] = 2 }) }
        assertFailsWith<IOException> { NavigatorProtocol.decode(ByteArray(NavigatorProtocol.MAX_RESPONSE + 1)) }
    }
}
