package org.enderlink.agent.network

import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Timeout(10)
class LanWorldBridgeTest {
    @Test
    fun `Minecraft LAN announcement keeps MOTD and substitutes proxy port`() {
        val original = "[MOTD]Friend's world[/MOTD][AD]51824[/AD]".toByteArray()
        val announcement = LanAnnouncement.parse(original)!!
        assertEquals(51824, announcement.port)
        assertEquals(announcement, LanAnnouncement.fromPacket(announcement.packet()))
        assertEquals("[MOTD]Friend's world[/MOTD][AD]40000[/AD]", announcement.withPort(40000).message)
    }

    @Test
    fun `invalid and oversized announcements are ignored`() {
        for (text in listOf("[MOTD]world[/MOTD][AD]0[/AD]", "[MOTD]world[/MOTD][AD]65536[/AD]",
            "[MOTD]world[/MOTD][AD]25565[/AD]trailer", "[MOTD]world[/MOTD][AD]abc[/AD]")) {
            assertNull(LanAnnouncement.parse(text.toByteArray()))
        }
        assertNull(LanAnnouncement.parse(ByteArray(1025) { 'x'.code.toByte() }))
        assertNull(LanAnnouncement.fromPacket(byteArrayOf(0, 0, 0, 0) + "[MOTD]world[/MOTD][AD]25565[/AD]".toByteArray()))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `received VPN announcement appears locally and proxy reaches game TCP`() {
        val own = InetAddress.getByName("127.0.0.2")
        val peer = InetAddress.getByName("127.0.0.1")
        val group = InetAddress.getByName("224.0.2.60")
        MulticastSocket(null).use { detector ->
            detector.reuseAddress = true
            detector.bind(InetSocketAddress(4445))
            detector.joinGroup(InetSocketAddress(group, 4445), NetworkInterface.getByInetAddress(peer))
            detector.soTimeout = 5000
            ServerSocket(0).use { game ->
                game.soTimeout = 5000
                val gameThread = Thread {
                    val sessions = (1..2).map {
                        val socket = game.accept()
                        Thread {
                            socket.use {
                                val value = it.getInputStream().read()
                                it.getOutputStream().write(value)
                            }
                        }.apply { start() }
                    }
                    sessions.forEach { it.join(2000) }
                }.apply { start() }
                try {
                    LanWorldBridge(own).use { bridge ->
                        bridge.updatePeers(listOf(NetworkPeerIdentity("peer", peer.hostAddress, true)))
                        val packet = LanAnnouncement("[MOTD]World[/MOTD][AD]${game.localPort}[/AD]", game.localPort).packet()
                        DatagramSocket(InetSocketAddress(peer, 0)).use { sender ->
                            sender.send(DatagramPacket(packet, packet.size, own, 4446))
                        }
                        val incoming = DatagramPacket(ByteArray(1025), 1025)
                        try { detector.receive(incoming) }
                        catch (error: java.net.SocketTimeoutException) { throw AssertionError("LAN bridge did not multicast: ${bridge.lastError}", error) }
                        assertEquals(peer, incoming.address)
                        val advertised = LanAnnouncement.parse(incoming.data.copyOf(incoming.length))!!
                        Socket().use { first ->
                            Socket().use { second ->
                                for (client in listOf(first, second)) {
                                    client.connect(InetSocketAddress(incoming.address, advertised.port), 2000)
                                    client.soTimeout = 2000
                                }
                                first.getOutputStream().write(42)
                                second.getOutputStream().write(43)
                                assertEquals(42, first.getInputStream().read())
                                assertEquals(43, second.getInputStream().read())
                            }
                        }
                    }
                } finally { gameThread.join(2000) }
            }
        }
    }
}
