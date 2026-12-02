package org.enderlink.agent.network

import org.enderlink.agent.FakeNetworkHelper
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@Timeout(25)
class NetworkAgentTest {
    @TempDir lateinit var root: Path

    @Test
    fun `server addresses are canonical HTTPS endpoints without credentials or paths`() {
        assertEquals("https://example.com", normalizeNetworkServer(" EXAMPLE.com:443/ "))
        assertEquals("https://192.168.1.83:8443", normalizeNetworkServer("192.168.1.83:8443"))
        for (invalid in listOf("", "http://example.com", "https://user:secret@example.com", "https://example.com/key", "example.com?token=secret", "example.com:0", "example.com:65536"))
            assertFailsWith<IOException>(invalid) { normalizeNetworkServer(invalid) }
    }

    @Test
    fun `switching servers and resetting preserves each registration and selected configuration`() {
        val directory = privateDirectory(root.resolve("agent"))
        val store = NetworkSettingsStore(directory, "https://default.example")
        store.select(false, "first.example:443")
        val first = store.current()
        Files.createDirectories(Path.of(first.stateDirectory))
        Files.writeString(Path.of(first.stateDirectory).resolve("identity"), "first-identity")
        store.configure(first.copy(hostname = "first-pc"))
        store.select(false, "second.example")
        val second = store.current()
        assertNotEquals(first.stateDirectory, second.stateDirectory)
        assertEquals("", second.authKeyFile)
        store.configure(second.copy(hostname = "second-pc"))
        store.select(false, "https://first.example/")
        assertEquals("first-pc", store.current().hostname)
        assertEquals(first.stateDirectory, store.current().stateDirectory)
        assertEquals("first-identity", Files.readString(Path.of(first.stateDirectory).resolve("identity")))
        store.select(true, "")
        assertEquals("https://default.example", NetworkSettingsStore(directory, "https://default.example").current().selectedServer)
        store.select(false, "second.example")
        assertEquals("second-pc", store.current().hostname)
    }

    @Test
    fun `import keeps legacy state and refuses to share it between different servers`() {
        val directory = privateDirectory(root.resolve("agent"))
        val store = NetworkSettingsStore(directory)
        val legacy = Files.createDirectory(root.resolve("legacy"))
        Files.writeString(legacy.resolve("identity"), "keep me")
        val config = root.resolve("config.json")
        Files.writeString(config, """{"control_url":"https://first.example","hostname":"old-pc","state_directory":"legacy"}""")
        store.importConfig(config)
        assertEquals(legacy.toString(), store.current().stateDirectory)
        assertEquals("old-pc", store.current().hostname)
        Files.writeString(config, """{"control_url":"https://second.example","hostname":"other","state_directory":"legacy"}""")
        assertFailsWith<IOException> { store.importConfig(config) }
        assertEquals("https://first.example", store.current().selectedServer)
        assertEquals("keep me", Files.readString(legacy.resolve("identity")))
    }

    @Test
    fun `unsafe subnets and failed saves preserve the previous settings`() {
        val directory = privateDirectory(root.resolve("agent"))
        val store = NetworkSettingsStore(directory, "https://server.example")
        val original = store.current()
        for (prefix in listOf("0.0.0.0/0", "100.120.0.1/24", "100.120.999.0/24", "100.120.00.0/24", "192.168.0.0/24")) {
            assertFailsWith<IOException> { store.configure(original.copy(ipv4Prefix = prefix)) }
            assertEquals(original, store.current())
        }
        // A nonempty directory cannot be replaced by an atomic settings file.
        Files.createDirectory(directory.resolve("settings.json"))
        Files.writeString(directory.resolve("settings.json/keep"), "keep")
        assertFailsWith<IOException> { store.select(false, "other.example") }
        assertEquals(original, store.current())
        assertEquals("keep", Files.readString(directory.resolve("settings.json/keep")))
    }

    @Test
    fun `two API clients share one helper and closing a client leaves the network running`() {
        val directory = root.resolve("agent")
        val starts = AtomicInteger()
        var launch: NetworkLaunch? = null
        val service = NetworkService(directory, "https://server.example") { request ->
            starts.incrementAndGet(); launch = request; fake(request, "normal")
        }
        NetworkAgentServer(directory) { service }.use { server ->
            val serving = Thread(server::serve).apply { start() }
            NetworkAgentClient(directory).use { first ->
                NetworkAgentClient(directory).use { second ->
                    configureFake(first)
                    first.connect()
                    val ready = await(second) { it.state == "READY" }
                    assertEquals("100.120.0.10", ready.ipv4)
                    assertEquals(1, ready.peerCount)
                    assertEquals(ready, first.status())
                    assertEquals("READY", second.connect().state)
                    first.close()
                    assertEquals("READY", second.status().state)
                    assertEquals(1, starts.get())
                    assertFailsWith<IOException> { second.selectServer(false, "other.example") }
                    val observer = Executors.newSingleThreadExecutor()
                    try {
                        val notification = observer.submit<NetworkSnapshot> { second.watch(ready.sequence) }
                        second.disconnect()
                        assertTrue(notification.get(3, TimeUnit.SECONDS).sequence > ready.sequence)
                    } finally { observer.shutdownNow() }
                    assertEquals("DISCONNECTED", await(second) { !it.active }.state)
                    assertTrue(Files.exists(launch!!.controlDirectory.resolve("cleanup-complete")))
                    val before = second.status()
                    assertEquals(before, second.watch(before.sequence - 1))
                }
            }
            server.close(); serving.join(3000); assertFalse(serving.isAlive)
        }
    }

    @Test
    fun `cancellation during connecting stops the child and permits another connection`() {
        val directory = root.resolve("agent")
        val launches = mutableListOf<NetworkLaunch>()
        NetworkService(directory, "https://server.example", { launches += it; fake(it, "slow") }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            service.connect()
            assertEquals("CONNECTING", service.snapshot().state)
            service.disconnect()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (service.snapshot().active && System.nanoTime() < deadline) Thread.sleep(25)
            assertEquals("DISCONNECTED", service.snapshot().state)
            assertTrue(Files.exists(launches.single().controlDirectory.resolve("cleanup-complete")))
            service.connect()
            assertEquals(2, launches.size)
        }
        assertTrue(Files.exists(launches.last().controlDirectory.resolve("cleanup-complete")))
    }

    @Test
    fun `invalid helper output cancels its process and does not become a ready session`() {
        val directory = root.resolve("agent")
        NetworkService(directory, "https://server.example", { fake(it, "invalid") }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            service.connect()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (service.snapshot().active && System.nanoTime() < deadline) Thread.sleep(25)
            assertEquals("ERROR", service.snapshot().state)
            assertFalse(service.snapshot().active)
            assertTrue(service.snapshot().error.isNotBlank())
        }
    }

    @Test
    fun `unauthenticated and oversized local requests do not change settings`() {
        val directory = root.resolve("agent")
        NetworkAgentServer(directory).use { server ->
            val serving = Thread(server::serve).apply { start() }
            NetworkAgentClient(directory).use { client ->
                val before = client.status()
                val port = readPrivateJson(directory.resolve("endpoint.json")).number("port").toInt()
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 2000
                    writeFrame(DataOutputStream(socket.getOutputStream()), """{"version":1,"token":"wrong","command":"select_server","useDefault":false,"address":"attacker.example"}""")
                    assertEquals(-1, socket.getInputStream().read())
                }
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 2000
                    DataOutputStream(socket.getOutputStream()).apply { writeInt(Int.MAX_VALUE); flush() }
                    assertEquals(-1, socket.getInputStream().read())
                }
                assertEquals(before, client.status())
                assertFailsWith<IOException> { NetworkAgentServer(directory) }
                assertEquals(before, client.status())
            }
            server.close(); serving.join(3000); assertFalse(serving.isAlive)
        }
        assertFalse(Files.exists(directory.resolve("endpoint.json")))
    }

    private fun configureFake(client: NetworkAgentClient) = client.configure(client.status().settings.copy(helperExecutable = fakeExecutable().toString()))
    private fun fakeExecutable() = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").contains("Windows")) "java.exe" else "java")
    private fun fake(launch: NetworkLaunch, mode: String): Process {
        val classes = Path.of(FakeNetworkHelper::class.java.protectionDomain.codeSource.location.toURI())
        return ProcessBuilder(fakeExecutable().toString(), "-cp", classes.toString(), FakeNetworkHelper::class.java.name,
            launch.controlDirectory.toString(), mode).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    }
    private fun await(client: NetworkAgentClient, predicate: (NetworkSnapshot) -> Boolean): NetworkSnapshot {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        var current = client.status()
        while (!predicate(current) && System.nanoTime() < deadline) current = client.watch(current.sequence)
        assertTrue(predicate(current), "Timed out: $current")
        return current
    }
}
