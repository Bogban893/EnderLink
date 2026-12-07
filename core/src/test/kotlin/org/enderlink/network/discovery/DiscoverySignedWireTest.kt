package org.enderlink.network.discovery

import kotlin.test.Test
import kotlin.test.assertContentEquals

class DiscoverySignedWireTest {
    @Test
    fun `ELD1 signed envelope retains its original length prefix and signature layout`() {
        val payload = byteArrayOf(7, 8)
        val signature = ByteArray(64) { 9 }
        val expected = byteArrayOf(0, 0, 0, 2, 7, 8) + signature
        assertContentEquals(expected, DiscoveryProtocol.signed(payload, signature))
        val (decodedPayload, decodedSignature) = DiscoveryProtocol.decodeSigned(expected)
        assertContentEquals(payload, decodedPayload)
        assertContentEquals(signature, decodedSignature)
    }
}
