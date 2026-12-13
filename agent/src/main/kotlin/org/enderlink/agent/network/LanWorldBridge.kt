package org.enderlink.agent.network

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Local Minecraft LAN announcements travel as bounded unicast over the VPN.
 * A receiver advertises a local proxy port, so Minecraft connects to the VPN IP.
 * The bridge does not change Minecraft saves or the game's TCP protocol.
 */
internal class LanWorldBridge(private val ownIp: InetAddress) : Closeable {
    private val group = InetAddress.getByName("224.0.2.60")
    private val multicastAddress = InetSocketAddress(group, 4445)
    private val capture = MulticastSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(4445))
        soTimeout = 1000
    }
    private val transport = try { DatagramSocket(InetSocketAddress(ownIp, 4446)).apply { soTimeout = 1000 } }
        catch (error: Exception) { capture.close(); throw error }
    private val interfaces = try { localMulticastInterfaces() }
        catch (error: Exception) { capture.close(); transport.close(); throw error }
    private val interfaceNames = interfaces.map { it.name }.toSet()
    private val proxies = ConcurrentHashMap<String, GameProxy>()
    private val sessions = Semaphore(32)
    @Volatile private var peers = emptySet<String>()
    @Volatile private var closed = false
    @Volatile var lastError: String = ""
        private set
    private val captureThread: Thread
    private val transportThread: Thread

    init {
        try {
            var joined = 0
            for (network in interfaces) {
                try { capture.joinGroup(multicastAddress, network); joined++ }
                catch (_: IOException) { /* Another interface may carry Minecraft's LAN traffic. */ }
            }
            if (joined == 0) throw IOException("Нет интерфейса для Minecraft LAN multicast")
            captureThread = Thread(::captureLoop, "enderlink-lan-capture").apply { isDaemon = true; start() }
            transportThread = Thread(::transportLoop, "enderlink-lan-transport").apply { isDaemon = true; start() }
        } catch (error: Exception) {
            capture.close(); transport.close()
            throw error
        }
    }

    fun updatePeers(identities: List<NetworkPeerIdentity>) {
        peers = identities.filter { it.online != false }.map(NetworkPeerIdentity::ipv4).toSet()
    }

    fun needsRestart(): Boolean = localMulticastInterfaces().map { it.name }.toSet() != interfaceNames

    private fun localMulticastInterfaces(): List<NetworkInterface> {
        val virtualInterface = NetworkInterface.getByInetAddress(ownIp)
        return multicastInterfaces().filter { it != virtualInterface || it.isLoopback }
    }

    private fun captureLoop() {
        val bytes = ByteArray(1025)
        val lastForwarded = HashMap<Int, Long>() // Only the capture thread owns this map.
        while (!closed) {
            try {
                val packet = DatagramPacket(bytes, bytes.size)
                capture.receive(packet)
                if (packet.address == ownIp || NetworkInterface.getByInetAddress(packet.address) == null) continue
                val announcement = LanAnnouncement.parse(packet.data.copyOfRange(packet.offset, packet.offset + packet.length)) ?: continue
                if (proxies.values.any { it.port == announcement.port }) continue
                val now = System.nanoTime()
                if (now - (lastForwarded[announcement.port] ?: 0L) < TimeUnit.SECONDS.toNanos(1)) continue
                if (lastForwarded.size >= 32 && announcement.port !in lastForwarded)
                    lastForwarded.minByOrNull { it.value }?.key?.let(lastForwarded::remove)
                lastForwarded[announcement.port] = now
                val payload = announcement.packet()
                for (peer in peers) {
                    try { transport.send(DatagramPacket(payload, payload.size, InetAddress.getByName(peer), 4446)) }
                    catch (_: IOException) { /* A disconnected peer does not stop local capture. */ }
                }
            } catch (_: SocketTimeoutException) { }
            catch (error: IOException) { if (closed) return else lastError = error.message.orEmpty() }
        }
    }

    private fun transportLoop() {
        val bytes = ByteArray(1030)
        while (!closed) {
            try {
                val packet = DatagramPacket(bytes, bytes.size)
                transport.receive(packet)
                val peer = packet.address.hostAddress
                if (peer !in peers || peer == ownIp.hostAddress) continue
                val announcement = LanAnnouncement.fromPacket(packet.data.copyOfRange(packet.offset, packet.offset + packet.length)) ?: continue
                val key = "$peer:${announcement.port}"
                val proxy = proxies.computeIfAbsent(key) {
                    if (proxies.size >= 32) throw IOException("Слишком много LAN-миров")
                    GameProxy(InetSocketAddress(packet.address, announcement.port))
                }
                val now = System.nanoTime()
                proxy.lastSeen = now
                if (now - proxy.lastBroadcast >= TimeUnit.SECONDS.toNanos(1)) {
                    proxy.lastBroadcast = now
                    broadcast(announcement.withPort(proxy.port))
                }
            } catch (_: SocketTimeoutException) { }
            catch (error: IOException) { if (closed) return else lastError = error.message.orEmpty() }
            finally { expireProxies() }
        }
    }

    private fun broadcast(announcement: LanAnnouncement) {
        val payload = announcement.bytes()
        val errors = mutableListOf<String>()
        var sent = 0
        var physicalSent = 0
        for (network in interfaces) {
            try {
                val local = Collections.list(network.inetAddresses).firstOrNull { it is Inet4Address && !it.isAnyLocalAddress }
                if (local == null) { errors += "${network.name}: нет локального IPv4"; continue }
                DatagramChannel.open(StandardProtocolFamily.INET).use { socket ->
                    socket.bind(InetSocketAddress(local, 0))
                    socket.setOption(StandardSocketOptions.IP_MULTICAST_IF, network)
                    socket.setOption(StandardSocketOptions.IP_MULTICAST_TTL, 0)
                    socket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true)
                    socket.send(ByteBuffer.wrap(payload), multicastAddress)
                    sent++
                    if (!network.isLoopback) physicalSent++
                }
            } catch (error: IOException) { errors += "${network.name}: ${error.message}" }
        }
        lastError = if (sent == 0 || interfaces.any { !it.isLoopback } && physicalSent == 0)
            errors.joinToString("; ") else ""
    }

    private fun expireProxies() {
        val now = System.nanoTime()
        for ((key, proxy) in proxies) {
            if (now - proxy.lastSeen > TimeUnit.SECONDS.toNanos(15) && proxy.isIdle &&
                proxies.remove(key, proxy)) proxy.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        capture.close(); transport.close()
        proxies.values.forEach(GameProxy::close)
        proxies.clear()
        if (Thread.currentThread() != captureThread) captureThread.join(2000)
        if (Thread.currentThread() != transportThread) transportThread.join(2000)
    }

    private inner class GameProxy(private val remote: InetSocketAddress) : Closeable {
        private val listener = ServerSocket(0, 16).apply { soTimeout = 1000 }
        private val active = ConcurrentHashMap.newKeySet<Socket>()
        val isIdle: Boolean get() = active.isEmpty()
        @Volatile var lastSeen = System.nanoTime()
        var lastBroadcast = 0L // Only the transport thread updates this field.
        val port: Int get() = listener.localPort
        private val thread = Thread({
            while (!closed && !listener.isClosed) {
                try {
                    val client = listener.accept()
                    if (NetworkInterface.getByInetAddress(client.inetAddress) == null) { client.close(); continue }
                    if (!sessions.tryAcquire()) { client.close(); continue }
                    active += client
                    Thread({
                        try {
                            Socket().use { upstream ->
                                active += upstream
                                upstream.connect(remote, 5000)
                                val reverse = Thread({
                                    try { client.getInputStream().copyTo(upstream.getOutputStream()) }
                                    catch (_: IOException) { }
                                    finally { runCatching { upstream.shutdownOutput() } }
                                }, "enderlink-lan-proxy-up").apply { isDaemon = true; start() }
                                try { upstream.getInputStream().copyTo(client.getOutputStream()) }
                                catch (_: IOException) { }
                                finally { client.close(); reverse.join(1000); active -= upstream }
                            }
                        } catch (_: IOException) { }
                        finally { active -= client; runCatching { client.close() }; sessions.release() }
                    }, "enderlink-lan-proxy-client").apply { isDaemon = true; start() }
                } catch (_: SocketTimeoutException) { }
                catch (_: IOException) { if (closed || listener.isClosed) return@Thread }
            }
        }, "enderlink-lan-proxy").apply { isDaemon = true; start() }

        override fun close() {
            listener.close()
            active.forEach { runCatching { it.close() } }
            if (Thread.currentThread() != thread) thread.join(2000)
        }
    }
}

internal data class LanAnnouncement(val message: String, val port: Int) {
    fun bytes(): ByteArray = message.toByteArray(Charsets.UTF_8)
    fun packet(): ByteArray = byteArrayOf(0x45, 0x4c, 0x4d, 0x31) + bytes() // ELM1
    fun withPort(nextPort: Int) = LanAnnouncement(message.replace(Regex("(?<=\\[AD])\\d+(?=\\[/AD])"), nextPort.toString()), nextPort)

    companion object {
        private val format = Regex("\\[MOTD].{0,900}\\[/MOTD]\\[AD]([0-9]{1,5})\\[/AD]", RegexOption.DOT_MATCHES_ALL)
        fun parse(bytes: ByteArray): LanAnnouncement? {
            if (bytes.isEmpty() || bytes.size > 1024) return null
            val text = try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: Exception) { return null }
            val port = format.matchEntire(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            if (port !in 1..65535 || text.any { it == '\u0000' }) return null
            return LanAnnouncement(text, port)
        }
        fun fromPacket(bytes: ByteArray): LanAnnouncement? =
            if (bytes.size in 5..1028 && bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0x45, 0x4c, 0x4d, 0x31)))
                parse(bytes.copyOfRange(4, bytes.size)) else null
    }
}

private fun multicastInterfaces(): List<NetworkInterface> = Collections.list(NetworkInterface.getNetworkInterfaces())
    .filter { runCatching { it.isUp && (it.supportsMulticast() || it.isLoopback) }.getOrDefault(false) }
