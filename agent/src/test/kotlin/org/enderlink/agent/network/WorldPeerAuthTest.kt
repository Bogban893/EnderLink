package org.enderlink.agent.network

import org.enderlink.network.connection.Connection
import org.enderlink.network.iroh.IrohProfile
import org.enderlink.network.tcp.TcpConnection
import org.enderlink.network.tcp.TcpListener
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(10)
class WorldPeerAuthTest {
    @TempDir lateinit var root: Path

    @Test
    fun `authenticated frames are delivered but tampering and replay are rejected`() {
        val senderPath = root.resolve("sender")
        val receiverPath = root.resolve("receiver")
        val senderId = IrohProfile.open(senderPath).use { it.id }
        val receiverId = IrohProfile.open(receiverPath).use { it.id }
        val senderCredentials = credentials(senderPath, receiverId)
        val receiverCredentials = credentials(receiverPath, senderId)
        for (attack in listOf("none", "tamper", "replay")) {
            TcpListener.open(0, "127.0.0.1").use { listener ->
                val result = AtomicReference<Throwable?>()
                val server = Thread {
                    try {
                        listener.accept(5000).use { raw ->
                            val (id, secured) = WorldPeerAuth.receiver(raw, receiverCredentials)
                            check(id == senderId)
                            if (attack == "tamper") {
                                assertFailsWith<IOException> { secured.receive() }
                            } else {
                                val first = secured.receive()
                                assertContentEquals("world".toByteArray(), first)
                                if (attack == "replay") assertFailsWith<IOException> { secured.receive() }
                            }
                        }
                    } catch (error: Throwable) { result.set(error) }
                }.apply { start() }
                try {
                    TcpConnection.connect(org.enderlink.network.connection.Endpoint("127.0.0.1", listener.port)).use { raw ->
                        val guarded = AttackConnection(raw, attack)
                        val secured = WorldPeerAuth.sender(guarded, senderCredentials, receiverId)
                        secured.send("world".toByteArray())
                    }
                } finally { server.join(5000) }
                assertNull(result.get(), "Receiver failed during $attack")
            }
        }
    }

    @Test
    fun `previous authentication version receives a clear incompatibility error`() {
        val receiverPath = root.resolve("receiver")
        val senderPath = root.resolve("sender")
        val senderId = IrohProfile.open(senderPath).use { it.id }
        TcpListener.open(0, "127.0.0.1").use { listener ->
            val result = AtomicReference<Throwable?>()
            val server = Thread {
                try {
                    listener.accept(5000).use { raw ->
                        WorldPeerAuth.receiver(raw, credentials(receiverPath, senderId))
                    }
                } catch (error: Throwable) { result.set(error) }
            }.apply { start() }
            try {
                TcpConnection.connect(org.enderlink.network.connection.Endpoint("127.0.0.1", listener.port)).use { raw ->
                    val oldHello = ByteArrayOutputStream().also { bytes ->
                        DataOutputStream(bytes).use { out ->
                            out.writeInt(0x454c5741)
                            out.writeByte(1)
                            out.writeUTF(senderId)
                            out.write(ByteArray(32))
                        }
                    }.toByteArray()
                    raw.send(oldHello)
                }
            } finally { server.join(5000) }
            assertTrue(result.get() is IOException)
            assertTrue(result.get()!!.message.orEmpty().contains("ELWA2"))
        }
    }

    private fun credentials(path: Path, allowed: String) = object : WorldPeerCredentials {
        override fun ownId() = IrohProfile.open(path).use { it.id }
        override fun sign(payload: ByteArray) = IrohProfile.open(path).use { it.signProof(payload) }
        override fun allows(peerId: String) = peerId == allowed
    }

    private class AttackConnection(private val delegate: Connection, private val attack: String) : Connection {
        private var sent = 0
        override fun send(payload: ByteArray) {
            sent++
            if (sent == 3 && attack == "tamper") {
                val changed = payload.clone()
                changed[0] = (changed[0].toInt() xor 1).toByte()
                delegate.send(changed)
            } else {
                delegate.send(payload)
                if (sent == 3 && attack == "replay") delegate.send(payload)
            }
        }
        override fun receive() = delegate.receive()
        override fun close() = delegate.close()
    }
}
