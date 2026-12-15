package org.enderlink.network.groups

import org.enderlink.network.iroh.SignedProof
import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID

/** ELC1 is separate from group membership ELG2. Chat has no durable history. */
data class GroupChatRequest(
    val operation: Operation,
    val nonce: ByteArray,
    val signerId: String,
    val groupId: String = "",
    val text: String = "",
    val acknowledged: List<String> = emptyList(),
) {
    enum class Operation { SEND, POLL }
}

data class GroupChatMessage(val id: String, val groupId: String, val senderId: String,
                            val text: String, val timeMs: Long)
data class GroupChatReceipt(val id: String, val delivered: Int, val online: Int)

object GroupChatProtocol {
    private const val MAGIC = 0x454c4331 // ELC1
    const val MAX_REQUEST = 4096
    const val MAX_RESPONSE = 256 * 1024
    const val MAX_MESSAGES = 64
    const val MAX_TEXT_BYTES = 2048

    fun encode(request: GroupChatRequest): ByteArray {
        validate(request)
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC); out.writeByte(request.operation.ordinal); out.write(request.nonce)
            out.writeUTF(request.signerId); out.writeUTF(request.groupId); out.writeUTF(request.text)
            out.writeByte(request.acknowledged.size)
            request.acknowledged.forEach(out::writeUTF)
        } }.toByteArray().also { if (it.size > MAX_REQUEST) throw IOException("Слишком большой запрос чата") }
    }

    fun decode(bytes: ByteArray): GroupChatRequest {
        if (bytes.size > MAX_REQUEST) throw IOException("Слишком большой запрос чата")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Неподдерживаемый протокол чата")
            val operation = GroupChatRequest.Operation.entries.getOrNull(input.readUnsignedByte())
                ?: throw IOException("Неизвестная операция чата")
            val nonce = ByteArray(32).also(input::readFully)
            val signer = input.readUTF()
            val group = input.readUTF()
            val text = input.readUTF()
            val count = input.readUnsignedByte()
            if (count > MAX_MESSAGES) throw IOException("Слишком много подтверждений чата")
            val request = GroupChatRequest(operation, nonce, signer, group, text, List(count) { input.readUTF() })
            if (input.available() != 0) throw IOException("Лишние данные чата")
            validate(request)
            request
        }
    }

    fun signed(payload: ByteArray, signature: ByteArray): ByteArray = SignedProof.encode(payload, signature, MAX_REQUEST)

    fun verifySigned(bytes: ByteArray): GroupChatRequest {
        val (payload, signature) = SignedProof.decode(bytes, MAX_REQUEST)
        return decode(payload).also { SignedProof.verify(it.signerId, payload, signature) }
    }

    fun encodeReceipt(receipt: GroupChatReceipt): ByteArray {
        validUuid(receipt.id)
        if (receipt.delivered !in 0..receipt.online || receipt.online > 256) throw IOException("Некорректное подтверждение чата")
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC); out.writeByte(0); out.writeUTF(receipt.id)
            out.writeShort(receipt.delivered); out.writeShort(receipt.online)
        } }.toByteArray()
    }

    fun decodeReceipt(bytes: ByteArray): GroupChatReceipt = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        if (input.readInt() != MAGIC || input.readUnsignedByte() != 0) throw IOException("Неподдерживаемый ответ чата")
        val result = GroupChatReceipt(validUuid(input.readUTF()), input.readUnsignedShort(), input.readUnsignedShort())
        if (input.available() != 0 || result.online > 256 || result.delivered > result.online)
            throw IOException("Некорректное подтверждение чата")
        result
    }

    fun encodeMessages(messages: List<GroupChatMessage>): ByteArray {
        if (messages.size > MAX_MESSAGES) throw IOException("Слишком много сообщений чата")
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC); out.writeByte(1); out.writeByte(messages.size)
            messages.forEach { message ->
                out.writeUTF(validUuid(message.id)); out.writeUTF(validUuid(message.groupId))
                out.writeUTF(canonicalEnderLinkId(message.senderId)); out.writeUTF(validText(message.text))
                out.writeLong(message.timeMs)
            }
        } }.toByteArray().also { if (it.size > MAX_RESPONSE) throw IOException("Слишком большой ответ чата") }
    }

    fun decodeMessages(bytes: ByteArray): List<GroupChatMessage> {
        if (bytes.size > MAX_RESPONSE) throw IOException("Слишком большой ответ чата")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC || input.readUnsignedByte() != 1) throw IOException("Неподдерживаемый ответ чата")
            val count = input.readUnsignedByte()
            if (count > MAX_MESSAGES) throw IOException("Слишком много сообщений чата")
            val messages = List(count) {
                GroupChatMessage(validUuid(input.readUTF()), validUuid(input.readUTF()),
                    canonicalEnderLinkId(input.readUTF()), validText(input.readUTF()), input.readLong())
            }
            if (input.available() != 0 || messages.map(GroupChatMessage::id).toSet().size != count)
                throw IOException("Некорректный ответ чата")
            messages
        }
    }

    private fun validate(request: GroupChatRequest) {
        if (request.nonce.size != 32) throw IOException("Неверный проверочный код")
        canonicalEnderLinkId(request.signerId)
        when (request.operation) {
            GroupChatRequest.Operation.SEND -> {
                validUuid(request.groupId); validText(request.text)
                if (request.acknowledged.isNotEmpty()) throw IOException("Лишние подтверждения чата")
            }
            GroupChatRequest.Operation.POLL -> if (request.groupId.isNotEmpty() || request.text.isNotEmpty())
                throw IOException("Лишние поля запроса чата")
        }
        if (request.acknowledged.size > MAX_MESSAGES || request.acknowledged.distinct().size != request.acknowledged.size)
            throw IOException("Некорректные подтверждения чата")
        request.acknowledged.forEach(::validUuid)
    }

    private fun validText(text: String): String {
        if (text.isBlank() || text.length > 1000 || text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES ||
            text.any(Char::isISOControl)) throw IOException("Сообщение чата: 1–1000 символов, до 2048 байт, без управляющих символов")
        return text
    }

    private fun validUuid(text: String): String {
        val parsed = try { UUID.fromString(text) } catch (error: IllegalArgumentException) {
            throw IOException("Некорректный ID чата или группы", error)
        }
        if (parsed.toString() != text) throw IOException("Некорректный ID чата или группы")
        return text
    }
}
