package org.enderlink.network.groups

import org.enderlink.network.iroh.SignedProof
import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** ELN1: a signed request for a short-lived, single-use Headscale enrollment key. */
data class EnrollmentRequest(val nonce: ByteArray, val signerId: String)

object EnrollmentProtocol {
    private const val MAGIC = 0x454c4e31 // ELN1
    const val MAX_REQUEST = 128
    const val MAX_RESPONSE = 4096

    fun encode(request: EnrollmentRequest): ByteArray {
        require(request.nonce.size == 32)
        val id = canonicalEnderLinkId(request.signerId)
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.write(request.nonce)
            out.writeUTF(id)
        } }.toByteArray().also { require(it.size <= MAX_REQUEST) }
    }

    fun signed(payload: ByteArray, signature: ByteArray): ByteArray = SignedProof.encode(payload, signature, MAX_REQUEST)

    fun verifySigned(bytes: ByteArray): EnrollmentRequest {
        val (payload, signature) = SignedProof.decode(bytes, MAX_REQUEST)
        val request = DataInputStream(ByteArrayInputStream(payload)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Неподдерживаемый запрос регистрации")
            val nonce = ByteArray(32).also(input::readFully)
            val id = canonicalEnderLinkId(input.readUTF())
            if (input.available() != 0) throw IOException("Лишние данные запроса регистрации")
            EnrollmentRequest(nonce, id)
        }
        SignedProof.verify(request.signerId, payload, signature)
        return request
    }

    fun encodeKey(key: String): ByteArray {
        if (key.length !in 1..1024 || key.any { it.isWhitespace() || it.isISOControl() })
            throw IOException("Некорректный ключ регистрации")
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeUTF(key)
        } }.toByteArray()
    }

    fun decodeKey(bytes: ByteArray): String {
        if (bytes.size > MAX_RESPONSE) throw IOException("Слишком большой ответ регистрации")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Неподдерживаемый ответ регистрации")
            val key = input.readUTF()
            if (input.available() != 0 || key.length !in 1..1024 || key.any { it.isWhitespace() || it.isISOControl() })
                throw IOException("Некорректный ключ регистрации")
            key
        }
    }
}
