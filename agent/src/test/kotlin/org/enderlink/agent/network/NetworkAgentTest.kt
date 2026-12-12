package org.enderlink.agent.network

import org.enderlink.agent.FakeNetworkHelper
import org.enderlink.agent.FakeNetworkProbe
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    fun `shared agent probes a virtual peer and keeps readiness separate from reachability`() {
        val directory = root.resolve("agent")
        val service = NetworkService(directory, "https://server.example", { fake(it, "normal") },
            { _, peer -> fakeProbe(peer) })
        NetworkAgentServer(directory) { service }.use { server ->
            val serving = Thread(server::serve).apply { start() }
            try {
                NetworkAgentClient(directory).use { client ->
                    configureFake(client)
                    assertFailsWith<IOException> { client.probe("100.120.0.2:25571") }
                    client.connect()
                    await(client) { it.state == "READY" }
                    assertFailsWith<IOException> { client.probe("192.168.1.1:25571") }
                    assertFailsWith<IOException> { client.probe("100.120.0.2:0") }
                    assertFailsWith<IOException> { client.probe("100.120.0.10:25571") }
                    val reachable = client.probe("100.120.0.2:25571")
                    assertEquals("READY", reachable.state)
                    assertEquals("REACHABLE", reachable.lastProbe?.state)
                    val refused = client.probe("100.120.0.2:25572")
                    assertEquals("READY", refused.state)
                    assertEquals("UNREACHABLE", refused.lastProbe?.state)
                    assertContains(refused.lastProbe?.message.orEmpty(), "refused")
                    val malformed = client.probe("100.120.0.2:25574")
                    assertEquals("READY", malformed.state)
                    assertEquals("ERROR", malformed.lastProbe?.state)
                    val worker = Executors.newSingleThreadExecutor()
                    try {
                        val pending = worker.submit<NetworkSnapshot> { client.probe("100.120.0.2:25573") }
                        await(client) { it.lastProbe?.state == "CHECKING" }
                        assertNull(client.disconnect().lastProbe)
                        assertNull(pending.get(5, TimeUnit.SECONDS).lastProbe)
                    } finally { worker.shutdownNow() }
                }
            } finally { server.close(); serving.join(3000); assertFalse(serving.isAlive) }
        }
    }

    @Test
    fun `shared agent reports observed peer route and rejects unknown route types`() {
        val directory = root.resolve("agent")
        val service = NetworkService(directory, "https://server.example") { fake(it, "routes") }
        NetworkAgentServer(directory) { service }.use { server ->
            val serving = Thread(server::serve).apply { start() }
            try {
                NetworkAgentClient(directory).use { client ->
                    configureFake(client)
                    client.connect()
                    val routed = await(client) { it.routes.isNotEmpty() }
                    assertEquals(listOf(NetworkPeerRoute("100.120.0.2", "DIRECT")), routed.routes)
                    assertEquals(routed.routes, client.status().routes)
                    client.disconnect()
                    assertTrue(client.status().routes.isEmpty())
                }
            } finally { server.close(); serving.join(3000); assertFalse(serving.isAlive) }
        }

        val badDirectory = root.resolve("bad-agent")
        NetworkService(badDirectory, "https://server.example", { fake(it, "invalid-routes") }).use { bad ->
            bad.configure(bad.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            bad.connect()
            val failed = await(bad) { it.state == "ERROR" }
            assertTrue(failed.routes.isEmpty())
            assertContains(failed.error, "состояние помощника")
        }
    }

    @Test
    fun `auto connect recovers a confirmed helper crash and manual disconnect cancels recovery`() {
        val starts = AtomicInteger()
        val service = NetworkService(root.resolve("recover"), "https://server.example", { request ->
            fake(request, if (starts.incrementAndGet() == 1) "crash" else "normal")
        }, longArrayOf(100, 100, 100))
        service.use {
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString(), autoConnect = true))
            service.connect()
            val recovered = await(service) { starts.get() == 2 && it.state == "READY" }
            assertEquals("100.120.0.10", recovered.ipv4)
            assertEquals(2, starts.get())
            service.disconnect()
            await(service) { it.state == "DISCONNECTED" && !it.active }
            Thread.sleep(250)
            assertEquals(2, starts.get())
        }

        val cancelledStarts = AtomicInteger()
        NetworkService(root.resolve("cancel-recover"), "https://server.example", { request ->
            cancelledStarts.incrementAndGet(); fake(request, "crash")
        }, longArrayOf(500, 500, 500)).use { cancelled ->
            cancelled.configure(cancelled.snapshot().settings.copy(helperExecutable = fakeExecutable().toString(), autoConnect = true))
            cancelled.connect()
            await(cancelled) { it.state == "ERROR" && !it.active }
            cancelled.disconnect()
            Thread.sleep(650)
            assertEquals(1, cancelledStarts.get())
        }
    }

    @Test
    fun `automatic recovery stops after a bounded number of attempts`() {
        val starts = AtomicInteger()
        NetworkService(root.resolve("bounded-recover"), "https://server.example", { request ->
            starts.incrementAndGet(); fake(request, "crash")
        }, longArrayOf(50, 50, 50)).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString(), autoConnect = true))
            service.connect()
            await(service) { starts.get() == 4 && it.state == "ERROR" && !it.active }
            Thread.sleep(250)
            assertEquals(4, starts.get())
        }
    }

    @Test
    fun `failed initial privilege launch does not repeatedly prompt`() {
        val starts = AtomicInteger()
        NetworkService(root.resolve("initial-failure"), "https://server.example", { _ ->
            starts.incrementAndGet()
            throw IOException("elevation denied")
        }, longArrayOf(50, 50, 50)).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString(), autoConnect = true))
            assertEquals("ERROR", service.connect().state)
            Thread.sleep(250)
            assertEquals(1, starts.get())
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
    fun `crashed helper reports failure and a later connection starts a new process`() {
        val directory = root.resolve("agent")
        val starts = AtomicInteger()
        NetworkService(directory, "https://server.example", { request ->
            fake(request, if (starts.incrementAndGet() == 1) "crash" else "normal")
        }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            service.connect()
            val failed = await(service) { it.state == "ERROR" && !it.active }
            assertContains(failed.error, "17")
            service.connect()
            assertEquals("READY", await(service) { it.state == "READY" }.state)
            assertEquals(2, starts.get())
        }
    }

    @Test
    fun `unconfirmed stop blocks another helper until the first exits`() {
        val directory = root.resolve("agent")
        val starts = AtomicInteger()
        var first: NetworkLaunch? = null
        NetworkService(directory, "https://server.example", 300, { request ->
            if (starts.incrementAndGet() == 1) {
                first = request
                fake(request, "hang-stop")
            } else fake(request, "normal")
        }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            service.connect()
            await(service) { it.state == "READY" }
            service.disconnect()
            val blocked = await(service) { it.state == "ERROR" && it.active }
            assertContains(blocked.error, "не подтвердил остановку")
            service.connect()
            assertEquals(1, starts.get())
            Files.writeString(requireNotNull(first).controlDirectory.resolve("release"), "1")
            await(service) { !it.active }
            service.connect()
            assertEquals("READY", await(service) { it.state == "READY" }.state)
            assertEquals(2, starts.get())
        }
    }

    @Test
    fun `failed stop request still closes the owner and stops renewing the lease`() {
        val directory = root.resolve("agent")
        var launch: NetworkLaunch? = null
        var child: Process? = null
        val service = NetworkService(directory, "https://server.example", { request ->
            launch = request; fake(request, "hang-stop").also { child = it }
        })
        try {
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            service.connect()
            await(service) { it.state == "READY" }
            val control = requireNotNull(launch).controlDirectory
            Files.createDirectory(control.resolve("stop"))
            val failure = assertFailsWith<IOException> { service.close() }
            assertContains(failure.message.orEmpty(), "lease больше не продлевается")
            val lease = Files.getLastModifiedTime(control.resolve("lease"))
            Thread.sleep(600)
            assertEquals(lease, Files.getLastModifiedTime(control.resolve("lease")))
            Files.writeString(control.resolve("release"), "1")
            assertTrue(requireNotNull(child).waitFor(5, TimeUnit.SECONDS))
        } finally {
            launch?.controlDirectory?.resolve("stop")?.let { if (Files.isDirectory(it)) Files.delete(it) }
            child?.destroyForcibly()
            service.close()
        }
    }

    @Test
    fun `failed stop request after invalid event reports error and expires the lease`() {
        val directory = root.resolve("agent")
        var launch: NetworkLaunch? = null
        var child: Process? = null
        val service = NetworkService(directory, "https://server.example", { request ->
            launch = request; fake(request, "hang-stop").also { child = it }
        })
        try {
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            service.connect()
            await(service) { it.state == "READY" }
            val control = requireNotNull(launch).controlDirectory
            Files.createDirectory(control.resolve("stop"))
            Files.writeString(control.resolve("event.json"), "not json")
            val failed = await(service) { it.state == "ERROR" }
            assertContains(failed.error, "lease")
            assertTrue(failed.active)
            val lease = Files.getLastModifiedTime(control.resolve("lease"))
            Thread.sleep(600)
            assertEquals(lease, Files.getLastModifiedTime(control.resolve("lease")))
            service.connect()
            assertTrue(service.snapshot().active)
            Files.writeString(control.resolve("release"), "1")
            assertTrue(requireNotNull(child).waitFor(5, TimeUnit.SECONDS))
            await(service) { !it.active }
        } finally {
            launch?.controlDirectory?.resolve("stop")?.let { if (Files.isDirectory(it)) Files.delete(it) }
            child?.destroyForcibly()
            service.close()
        }
    }

    @Test
    fun `new agent waits for an old helper after unconfirmed shutdown`() {
        val directory = root.resolve("agent")
        var oldLaunch: NetworkLaunch? = null
        var oldChild: Process? = null
        val old = NetworkService(directory, "https://server.example", { request ->
            oldLaunch = request; fake(request, "hang-stop").also { oldChild = it }
        })
        try {
            old.configure(old.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            old.connect()
            await(old) { it.state == "READY" }
            val control = requireNotNull(oldLaunch).controlDirectory
            Files.createDirectory(control.resolve("stop"))
            assertFailsWith<IOException> { old.close() }
            val starts = AtomicInteger()
            NetworkService(directory, "https://server.example", { request ->
                starts.incrementAndGet(); fake(request, "normal")
            }).use { replacement ->
                assertFailsWith<IOException> { replacement.connect() }
                Files.setLastModifiedTime(control.resolve("lease"), FileTime.fromMillis(System.currentTimeMillis() - 30_000))
                assertContains(assertFailsWith<IOException> { replacement.connect() }.message.orEmpty(), "ещё работает")
                assertEquals(0, starts.get())
                Files.writeString(control.resolve("release"), "1")
                assertTrue(requireNotNull(oldChild).waitFor(5, TimeUnit.SECONDS))
                replacement.connect()
                assertEquals("READY", await(replacement) { it.state == "READY" }.state)
                assertEquals(1, starts.get())
            }
        } finally {
            oldLaunch?.controlDirectory?.resolve("stop")?.let { if (Files.isDirectory(it)) Files.delete(it) }
            oldChild?.destroyForcibly()
            old.close()
        }
    }

    @Test
    fun `legacy run without process record blocks reconnect until its lease expires`() {
        val directory = root.resolve("agent")
        val oldRun = Files.createDirectories(directory.resolve("runs/session-before-owner-record"))
        Files.writeString(oldRun.resolve("lease"), "1")
        val starts = AtomicInteger()
        NetworkService(directory, "https://server.example", { request ->
            starts.incrementAndGet(); fake(request, "normal")
        }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            assertContains(assertFailsWith<IOException> { service.connect() }.message.orEmpty(), "lease")
            assertEquals(0, starts.get())
            Files.setLastModifiedTime(oldRun.resolve("lease"), FileTime.fromMillis(System.currentTimeMillis() - 30_000))
            service.connect()
            assertEquals("READY", await(service) { it.state == "READY" }.state)
            assertEquals(1, starts.get())
        }
    }

    @Test
    fun `launcher refusal does not leave a lease that blocks retry`() {
        val directory = root.resolve("agent")
        val starts = AtomicInteger()
        NetworkService(directory, "https://server.example", { request ->
            if (starts.incrementAndGet() == 1) throw IOException("elevation denied")
            fake(request, "normal")
        }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            assertEquals("ERROR", service.connect().state)
            service.connect()
            assertEquals("READY", await(service) { it.state == "READY" }.state)
            assertEquals(2, starts.get())
        }
    }

    @Test
    fun `agent releases endpoint and lock when service shutdown is interrupted`() {
        val directory = root.resolve("agent")
        var child: Process? = null
        val service = NetworkService(directory, "https://server.example", { request ->
            fake(request, "normal").also { child = it }
        })
        val server = NetworkAgentServer(directory) { service }
        val serving = Thread(server::serve).apply { start() }
        try {
            NetworkAgentClient(directory).use { client ->
                configureFake(client)
                client.connect()
                await(client) { it.state == "READY" }
            }
            val failure = AtomicReference<Throwable>()
            val closing = Thread {
                Thread.currentThread().interrupt()
                try { server.close() } catch (e: Throwable) { failure.set(e) }
            }.apply { start() }
            closing.join(3000)
            assertFalse(closing.isAlive)
            assertIs<IOException>(failure.get())
            serving.join(3000)
            assertFalse(serving.isAlive)
            assertFalse(Files.exists(directory.resolve("endpoint.json")))
            assertTrue(requireNotNull(child).waitFor(5, TimeUnit.SECONDS))
            NetworkAgentServer(directory).use { replacement ->
                assertTrue(Files.exists(directory.resolve("endpoint.json")))
                replacement.close()
            }
        } finally {
            server.close()
            child?.destroyForcibly()
        }
    }

    @Test
    fun `agent releases lock even if endpoint cleanup fails`() {
        val directory = root.resolve("agent")
        val server = NetworkAgentServer(directory)
        val serving = Thread(server::serve).apply { start() }
        val endpoint = directory.resolve("endpoint.json")
        try {
            Files.delete(endpoint)
            Files.createDirectory(endpoint)
            Files.writeString(endpoint.resolve("keep"), "keep")
            assertFailsWith<IOException> { server.close() }
            serving.join(3000)
            assertFalse(serving.isAlive)
            assertEquals("keep", Files.readString(endpoint.resolve("keep")))
            Files.delete(endpoint.resolve("keep"))
            Files.delete(endpoint)
            NetworkAgentServer(directory).use { }
        } finally {
            server.close()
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
    private fun fakeProbe(peer: String): Process {
        val classes = Path.of(FakeNetworkProbe::class.java.protectionDomain.codeSource.location.toURI())
        return ProcessBuilder(fakeExecutable().toString(), "-cp", classes.toString(), FakeNetworkProbe::class.java.name, peer)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start().also { it.outputStream.close() }
    }
    private fun await(client: NetworkAgentClient, predicate: (NetworkSnapshot) -> Boolean): NetworkSnapshot {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        var current = client.status()
        while (!predicate(current) && System.nanoTime() < deadline) current = client.watch(current.sequence)
        assertTrue(predicate(current), "Timed out: $current")
        return current
    }

    private fun await(service: NetworkService, predicate: (NetworkSnapshot) -> Boolean): NetworkSnapshot {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        var current = service.snapshot()
        while (!predicate(current) && System.nanoTime() < deadline) {
            Thread.sleep(25)
            current = service.snapshot()
        }
        assertTrue(predicate(current), "Timed out: $current")
        return current
    }
}
