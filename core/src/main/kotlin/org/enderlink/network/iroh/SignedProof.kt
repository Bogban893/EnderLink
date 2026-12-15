package org.enderlink.network.iroh

import computer.iroh.EndpointId
import computer.iroh.Signature
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Shared length-prefixed Ed25519 proof for versioned coordinator protocols. */
object SignedProof {
    fun encode(payload: ByteArray, signature: ByteArray, maxPayload: Int): ByteArray {
        require(payload.size in 1..maxPayload && signature.size == 64)
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(payload.size)
            out.write(payload)
            out.write(signature)
        } }.toByteArray()
    }

    fun decode(bytes: ByteArray, maxPayload: Int): Pair<ByteArray, ByteArray> {
        if (bytes.size > maxPayload + 68 || bytes.size < 69) throw IOException("Некорректная длина подписанного запроса")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val length = input.readInt()
            if (length !in 1..maxPayload || bytes.size != length + 68)
                throw IOException("Некорректная длина подписанного запроса")
            ByteArray(length).also(input::readFully) to ByteArray(64).also(input::readFully)
        }
    }

    fun verify(signerId: String, payload: ByteArray, signature: ByteArray) {
        if (signature.size != 64) throw IOException("Неверная длина подписи")
        try {
            EndpointId.fromString(canonicalEnderLinkId(signerId)).use { id ->
                Signature.fromBytes(signature).use { id.verify(payload, it) }
            }
        } catch (e: Exception) { throw IOException("Подпись ID не подтверждена", e) }
    }
}
