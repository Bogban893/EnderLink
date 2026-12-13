package org.enderlink.agent.network

import org.enderlink.network.connection.Connection
import org.enderlink.network.iroh.SignedProof
import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Local profile operations are short-lived; the profile is never held during a transfer. */
interface WorldPeerCredentials {
    fun ownId(): String
    fun sign(payload: ByteArray): ByteArray
    fun allows(peerId: String): Boolean
}

/** ELWA2 authenticates ephemeral keys with both EnderLink identities and protects every ELW4 frame. */
internal object WorldPeerAuth {
    private const val MAGIC = 0x454c5741 // ELWA
    private const val VERSION = 2
    private val random = SecureRandom()

    fun sender(connection: Connection, credentials: WorldPeerCredentials, expectedReceiver: String): Connection {
        val own = canonicalEnderLinkId(credentials.ownId())
        val expected = canonicalEnderLinkId(expectedReceiver)
        if (!credentials.allows(expected)) throw IOException("Получатель не состоит с вами в принятой группе")
        val ephemeral = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val nonce = ByteArray(32).also(random::nextBytes)
        connection.send(hello(own, nonce, ephemeral.public.encoded))
        val receiver = readHello(connection)
        if (receiver.id != expected) throw IOException("ID получателя не совпадает с выбранным участником")
        val transcript = transcript(own, receiver.id, nonce, receiver.nonce,
            ephemeral.public.encoded, receiver.publicKey)
        connection.send(signature(credentials, transcript + byteArrayOf(0)))
        SignedProof.verify(receiver.id, transcript + byteArrayOf(1), readSignature(connection))
        return secured(connection, ephemeral, receiver.publicKey, transcript, sender = true)
    }

    fun receiver(connection: Connection, credentials: WorldPeerCredentials): Pair<String, Connection> {
        val sender = readHello(connection)
        if (!credentials.allows(sender.id)) throw IOException("Отправитель не состоит с вами в принятой группе")
        val own = canonicalEnderLinkId(credentials.ownId())
        val ephemeral = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val nonce = ByteArray(32).also(random::nextBytes)
        connection.send(hello(own, nonce, ephemeral.public.encoded))
        val transcript = transcript(sender.id, own, sender.nonce, nonce,
            sender.publicKey, ephemeral.public.encoded)
        SignedProof.verify(sender.id, transcript + byteArrayOf(0), readSignature(connection))
        connection.send(signature(credentials, transcript + byteArrayOf(1)))
        return sender.id to secured(connection, ephemeral, sender.publicKey, transcript, sender = false)
    }

    private fun secured(connection: Connection, ephemeral: KeyPair, peerKey: ByteArray,
                        transcript: ByteArray, sender: Boolean): Connection {
        val public = try { KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(peerKey)) }
            catch (e: Exception) { throw IOException("Некорректный временный ключ собеседника", e) }
        val exchange = KeyAgreement.getInstance("X25519")
        exchange.init(ephemeral.private)
        exchange.doPhase(public, true)
        val shared = exchange.generateSecret()
        if (shared.all { it == 0.toByte() }) throw IOException("Недопустимый общий ключ передачи")
        val context = MessageDigest.getInstance("SHA-256").digest(transcript)
        val secret = hmac(context, shared)
        val senderKey = expand(secret, "ELWA2 sender key", 32)
        val receiverKey = expand(secret, "ELWA2 receiver key", 32)
        val senderNonce = expand(secret, "ELWA2 sender nonce", 4)
        val receiverNonce = expand(secret, "ELWA2 receiver nonce", 4)
        return if (sender) ProtectedWorldConnection(connection, senderKey, receiverKey, senderNonce, receiverNonce, context)
            else ProtectedWorldConnection(connection, receiverKey, senderKey, receiverNonce, senderNonce, context)
    }

    private fun hmac(key: ByteArray, value: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(value)
    }

    private fun expand(key: ByteArray, label: String, size: Int): ByteArray =
        hmac(key, label.toByteArray(Charsets.US_ASCII) + byteArrayOf(1)).copyOf(size)

    private fun signature(credentials: WorldPeerCredentials, payload: ByteArray): ByteArray =
        credentials.sign(payload).also { if (it.size != 64) throw IOException("Неверная подпись профиля") }

    private data class Hello(val id: String, val nonce: ByteArray, val publicKey: ByteArray)

    private fun hello(id: String, nonce: ByteArray, publicKey: ByteArray) = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            output.writeByte(VERSION)
            output.writeUTF(id)
            output.write(nonce)
            output.writeShort(publicKey.size)
            output.write(publicKey)
        }
    }.toByteArray()

    private fun readHello(connection: Connection): Hello {
        val bytes = connection.receive() ?: throw IOException("Собеседник отключился при проверке ID")
        if (bytes.size !in 70..256) throw IOException("Некорректное приветствие передачи мира")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION)
                throw IOException("Несовместимый протокол проверки ID мира (требуется ELWA2)")
            val id = canonicalEnderLinkId(input.readUTF())
            val nonce = ByteArray(32).also(input::readFully)
            val size = input.readUnsignedShort()
            if (size !in 32..128 || input.available() != size) throw IOException("Некорректный временный ключ передачи")
            Hello(id, nonce, ByteArray(size).also(input::readFully))
        }
    }

    private fun readSignature(connection: Connection): ByteArray =
        (connection.receive() ?: throw IOException("Собеседник отключился при проверке подписи"))
            .also { if (it.size != 64) throw IOException("Некорректная подпись собеседника") }

    private fun transcript(sender: String, receiver: String, senderNonce: ByteArray, receiverNonce: ByteArray,
                           senderKey: ByteArray, receiverKey: ByteArray) = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            output.writeByte(VERSION)
            output.writeUTF(sender)
            output.writeUTF(receiver)
            output.write(senderNonce)
            output.write(receiverNonce)
            output.writeShort(senderKey.size)
            output.write(senderKey)
            output.writeShort(receiverKey.size)
            output.write(receiverKey)
        }
    }.toByteArray()
}

/** One reader and concurrent senders, matching Connection's ownership contract. */
private class ProtectedWorldConnection(
    private val underlying: Connection,
    sendingKey: ByteArray,
    receivingKey: ByteArray,
    private val sendingPrefix: ByteArray,
    private val receivingPrefix: ByteArray,
    private val context: ByteArray,
) : Connection {
    private val sendLock = Any()
    private val sendKey = SecretKeySpec(sendingKey, "AES")
    private val receiveKey = SecretKeySpec(receivingKey, "AES")
    private var sendCounter = 0L
    private var receiveCounter = 0L

    override fun send(payload: ByteArray) = synchronized(sendLock) {
        if (sendCounter == Long.MAX_VALUE) throw IOException("Счётчик защищённой передачи исчерпан")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sendKey, GCMParameterSpec(128, nonce(sendingPrefix, sendCounter++)))
        cipher.updateAAD(context)
        underlying.send(cipher.doFinal(payload))
    }

    override fun receive(): ByteArray? {
        if (receiveCounter == Long.MAX_VALUE) throw IOException("Счётчик защищённой передачи исчерпан")
        val frame = underlying.receive() ?: return null
        if (frame.size < 16) throw IOException("Повреждён защищённый кадр мира")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, receiveKey, GCMParameterSpec(128, nonce(receivingPrefix, receiveCounter++)))
        cipher.updateAAD(context)
        return try { cipher.doFinal(frame) }
            catch (e: AEADBadTagException) { underlying.close(); throw IOException("Нарушена целостность защищённой передачи мира", e) }
    }

    override fun close() = underlying.close()

    private fun nonce(prefix: ByteArray, counter: Long): ByteArray =
        prefix + ByteBuffer.allocate(8).putLong(counter).array()
}
