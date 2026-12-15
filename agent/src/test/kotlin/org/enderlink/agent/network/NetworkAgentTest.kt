package org.enderlink.agent.network

import org.enderlink.agent.FakeNetworkHelper
import org.enderlink.agent.FakeNetworkProbe
import org.enderlink.coordinator.CoordinatorService
import org.enderlink.network.iroh.IrohProfile
import org.enderlink.network.groups.NavigatorConfiguration
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.DataOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Socket
import java.net.ServerSocket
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
    fun `closed client never starts an agent or creates its state directory`() {
        val directory = root.resolve("closed-client")
        val client = NetworkAgentClient(directory)
        client.close()
        assertFailsWith<IOException> { client.ensureRunning() }
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `authenticated agent error is reported immediately without starting a second JVM`() {
        val directory = privateDirectory(root.resolve("failed-agent"))
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            writePrivateJson(directory.resolve("endpoint.json"), mapOf("version" to 1, "port" to listener.localPort, "token" to "test"))
            val failure = AtomicReference<Throwable>()
            val responder = Thread {
                try { listener.accept().use { socket ->
                    socket.soTimeout = 3000
                    readFrame(DataInputStream(socket.getInputStream()))
                    writeFrame(DataOutputStream(socket.getOutputStream()),
                        """{"version":1,"ok":false,"error":"ZipFile invalid LOC header (bad signature)"}""")
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NetworkAgentClient(directory).use { client ->
                assertContains(assertFailsWith<IOException> { client.ensureRunning() }.message.orEmpty(), "ZipFile invalid LOC header")
            }
            responder.join(3000)
            failure.get()?.let { throw it }
            assertFalse(Files.exists(directory.resolve("start.lock")))
        }
    }

    @Test
    fun `shutdown bypasses status and confirms exit of an older agent with a broken snapshot`() {
        val directory = privateDirectory(root.resolve("old-agent"))
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            val endpoint = directory.resolve("endpoint.json")
            writePrivateJson(endpoint, mapOf("version" to 1, "port" to listener.localPort, "token" to "test"))
            val command = AtomicReference<String>()
            val failure = AtomicReference<Throwable>()
            val responder = Thread {
                try { listener.accept().use { socket ->
                    socket.soTimeout = 3000
                    command.set(jsonObject(readFrame(DataInputStream(socket.getInputStream()))).string("command"))
                    writeFrame(DataOutputStream(socket.getOutputStream()),
                        """{"version":1,"ok":false,"error":"ZipFile invalid LOC header (bad signature)"}""")
                    Files.delete(endpoint)
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NetworkCommand.execute(arrayOf("shutdown", "--state", directory.toString()))
            responder.join(3000)
            failure.get()?.let { throw it }
            assertEquals("shutdown", command.get())
            assertFalse(Files.exists(endpoint))
            assertFalse(Files.exists(directory.resolve("start.lock")))
        }
    }

    @Test
    fun `agent with private JVM classpath finds the native helper in its original installation`() {
        val property = "enderlink.network.installation"
        val before = System.getProperty(property)
        val installation = Files.createDirectory(root.resolve("installation"))
        val windows = System.getProperty("os.name").lowercase().contains("windows")
        val platform = if (windows) "windows-amd64" else "linux-amd64"
        val helper = Files.createDirectories(installation.resolve("network-helper/$platform"))
            .resolve(if (windows) "enderlink-network.exe" else "enderlink-network")
        Files.writeString(helper, "test helper path")
        try {
            System.setProperty(property, installation.toString())
            val captured = AtomicReference<Path>()
            NetworkService(root.resolve("runtime-agent"), "https://server.example", { launch ->
                captured.set(launch.executable)
                fake(launch, "normal")
            }).use { service ->
                service.connect()
                await(service) { it.state == "READY" }
                assertEquals(helper, captured.get())
            }
        } finally {
            if (before == null) System.clearProperty(property) else System.setProperty(property, before)
        }
    }

    @Test
    fun `automatic connection waits for accepted group then starts after creation`() {
        CoordinatorService.open(groupsPath = root.resolve("groups.db")).use { coordinator ->
            coordinator.start()
            val directory = root.resolve("auto-agent")
            val key = root.resolve("existing-enrollment.key")
            Files.writeString(key, "test-key")
            val starts = AtomicInteger()
            val service = NetworkService(directory, "https://server.example", { request ->
                starts.incrementAndGet()
                fake(request, "normal")
            }, NetworkGroups(root.resolve("auto-profile")))
            service.configure(service.snapshot().settings.copy(coordinatorUrl = "http://127.0.0.1:${coordinator.port}",
                helperExecutable = fakeExecutable().toString(), authKeyFile = key.toString(), autoConnect = true))
            NetworkAgentServer(directory) { service }.use { server ->
                val thread = Thread(server::serve).apply { start() }
                try {
                    NetworkAgentClient(directory).use { client ->
                        Thread.sleep(250)
                        assertEquals("DISCONNECTED", client.status().state)
                        assertEquals(0, starts.get())
                        client.groups("create", name = "Friends")
                        assertEquals("READY", await(client) { it.state == "READY" }.state)
                        assertEquals(1, starts.get())
                    }
                } finally { server.close(); thread.join(2000) }
            }
        }
    }

    @Test
    fun `two local API clients discover one navigator and join a password network`() {
        CoordinatorService.open(groupsPath = root.resolve("groups.db"),
            configuration = NavigatorConfiguration("https://server.example")).use { coordinator ->
            coordinator.start()
            val url = "http://127.0.0.1:${coordinator.port}"
            val firstDir = root.resolve("first-agent")
            val secondDir = root.resolve("second-agent")
            val noHelper: (NetworkLaunch) -> Process = { throw IOException("Helper must not start for groups") }
            val firstService = NetworkService(firstDir, "https://server.example", noHelper,
                NetworkGroups(root.resolve("first-profile")))
            val secondService = NetworkService(secondDir, "https://server.example", noHelper,
                NetworkGroups(root.resolve("second-profile")))
            NetworkAgentServer(firstDir) { firstService }.use { firstServer ->
                NetworkAgentServer(secondDir) { secondService }.use { secondServer ->
                    val firstThread = Thread(firstServer::serve).apply { start() }
                    val secondThread = Thread(secondServer::serve).apply { start() }
                    try {
                        NetworkAgentClient(firstDir).use { first ->
                            NetworkAgentClient(secondDir).use { second ->
                                assertEquals("https://server.example", first.selectNavigator(url).settings.selectedServer)
                                assertEquals(url, second.selectNavigator(url).settings.coordinatorUrl)
                                val created = first.groups("create", name = "Friends", password = "secret")
                                val groupId = created.result.groups.single().id
                                assertFailsWith<IOException> { second.groups("join", groupId, password = "wrong") }
                                assertTrue(second.groups("list").result.groups.isEmpty())
                                val joined = second.groups("join", groupId, password = "secret")
                                assertTrue(joined.result.groups.single().accepted)
                                val friendId = joined.ownId
                                assertContains(first.groups("list").result.allowedPeers, friendId)
                                second.chatStatus() // Start one background receiver for all local clients.
                                var delivered: NetworkChatSendResult? = null
                                repeat(30) {
                                    if (delivered == null) {
                                        delivered = try { first.chatSend(groupId, "hello from agent") }
                                            catch (error: IOException) {
                                                if (!error.message.orEmpty().contains("Нет активных получателей")) throw error
                                                Thread.sleep(100)
                                                null
                                            }
                                    }
                                }
                                assertEquals(1, delivered?.receipt?.delivered)
                                NetworkAgentClient(secondDir).use { otherView ->
                                    assertEquals("hello from agent", otherView.chatStatus().messages.single().text)
                                }
                                first.groups("revoke", groupId, friendId)
                                assertTrue(second.groups("list").result.groups.isEmpty())
                                assertFailsWith<IOException> { second.groups("join", groupId, password = "secret") }
                                assertFailsWith<IOException> { second.groups("invite", groupId, created.ownId) }
                            }
                        }
                    } finally {
                        firstServer.close(); secondServer.close()
                        firstThread.join(2000); secondThread.join(2000)
                    }
                }
            }
        }
    }

    @Test
    fun `navigator failures keep selected settings and existing registrations`() {
        val config = NavigatorConfiguration("https://first.example")
        CoordinatorService.open(configuration = config).use { navigator ->
            CoordinatorService.open().use { legacy ->
                navigator.start(); legacy.start()
                NetworkService(root.resolve("navigator"), "https://default.example") { throw IOException("No helper") }.use { service ->
                    val url = "http://127.0.0.1:${navigator.port}"
                    val selected = service.selectNavigator(url).settings
                    val state = Files.createDirectories(Path.of(selected.stateDirectory))
                    Files.writeString(state.resolve("identity"), "keep registration")
                    val before = service.snapshot()
                    assertFailsWith<IOException> { service.selectNavigator("http://127.0.0.1:${legacy.port}") }
                    assertEquals(before, service.snapshot())
                    assertEquals(state.toString(), service.selectNavigator(url).settings.stateDirectory)
                    assertEquals("keep registration", Files.readString(state.resolve("identity")))
                    val restored = NetworkSettingsStore(root.resolve("navigator"), "https://default.example").current()
                    assertEquals(url, restored.coordinatorUrl)
                    assertEquals(config.controlUrl, restored.selectedServer)
                }
            }
        }
    }

    @Test
    fun `server addresses are canonical HTTPS endpoints without credentials or paths`() {
        assertEquals("https://example.com", normalizeNetworkServer(" EXAMPLE.com:443/ "))
        assertEquals("https://192.168.1.83:8443", normalizeNetworkServer("192.168.1.83:8443"))
        for (invalid in listOf("", "http://example.com", "https://user:secret@example.com", "https://example.com/key", "example.com?token=secret", "example.com:0", "example.com:65536"))
            assertFailsWith<IOException>(invalid) { normalizeNetworkServer(invalid) }
        assertEquals("https://coordinator.example", normalizeCoordinatorUrl("COORDINATOR.example:443"))
        assertEquals("http://127.0.0.1:28770", normalizeCoordinatorUrl("http://127.0.0.1:28770"))
        for (invalid in listOf("http://example.com", "https://user@example.com", "https://example.com/path"))
            assertFailsWith<IOException>(invalid) { normalizeCoordinatorUrl(invalid) }
    }

    @Test
    fun `switching servers and resetting preserves each registration and selected configuration`() {
        val directory = privateDirectory(root.resolve("agent"))
        val store = NetworkSettingsStore(directory, "https://default.example")
        store.select(false, "first.example:443")
        val first = store.current()
        Files.createDirectories(Path.of(first.stateDirectory))
        Files.writeString(Path.of(first.stateDirectory).resolve("identity"), "first-identity")
        store.configure(first.copy(hostname = "first-pc", coordinatorUrl = "https://coord.first.example"))
        store.select(false, "second.example")
        val second = store.current()
        assertNotEquals(first.stateDirectory, second.stateDirectory)
        assertEquals("", second.authKeyFile)
        assertEquals("", second.coordinatorUrl)
        store.configure(second.copy(hostname = "second-pc"))
        store.select(false, "https://first.example/")
        assertEquals("first-pc", store.current().hostname)
        assertEquals("https://coord.first.example", store.current().coordinatorUrl)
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
    fun `first connect enrolls once and removes the temporary key after readiness`() {
        val directory = root.resolve("auto-enroll")
        val calls = AtomicInteger()
        val launchFailure = AtomicReference<Throwable>()
        var temporaryKey: Path? = null
        NetworkService(directory, "https://server.example", { launch ->
            try {
                val config = readPrivateJson(launch.config, 8192)
                val key = config.string("auth_key_file")
                if (key.isNotBlank()) {
                    val keyPath = Path.of(key)
                    temporaryKey = keyPath
                    assertEquals("tskey-auth-local-test", Files.readString(keyPath))
                } else assertEquals(1, calls.get())
                val state = Path.of(config.string("state_directory"))
                Files.writeString(state.resolve("tailscaled.state"), "registered")
                fake(launch, "normal")
            } catch (error: Throwable) { launchFailure.set(error); throw error }
        }, { url ->
            assertEquals("http://127.0.0.1:28770", url)
            calls.incrementAndGet()
            "tskey-auth-local-test"
        }).use { service ->
            val initial = service.snapshot().settings
            service.configure(initial.copy(helperExecutable = fakeExecutable().toString(),
                coordinatorUrl = "http://127.0.0.1:28770"))
            service.connect()
            launchFailure.get()?.let { throw it }
            await(service) { it.state == "READY" && temporaryKey?.let { key -> !Files.exists(key) } == true }
            assertEquals(1, calls.get())
            service.disconnect()
            await(service) { it.state == "DISCONNECTED" && !it.active }
            service.connect()
            await(service) { it.state == "READY" }
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `failed enrollment does not start helper or create a key file`() {
        val directory = root.resolve("enroll-failure")
        val starts = AtomicInteger()
        NetworkService(directory, "https://server.example", { launch ->
            starts.incrementAndGet(); fake(launch, "normal")
        }, { throw IOException("Invitation not accepted") }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString(),
                coordinatorUrl = "http://127.0.0.1:28770"))
            assertContains(assertFailsWith<IOException> { service.connect() }.message.orEmpty(), "Invitation")
            assertEquals(0, starts.get())
            assertEquals("DISCONNECTED", service.snapshot().state)
        }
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
        val peerId = IrohProfile.open(root.resolve("peer-profile")).use { it.id }
        val service = NetworkService(directory, "https://server.example") { fake(it, "routes:$peerId") }
        NetworkAgentServer(directory) { service }.use { server ->
            val serving = Thread(server::serve).apply { start() }
            try {
                NetworkAgentClient(directory).use { client ->
                    configureFake(client)
                    client.connect()
                    val routed = await(client) { it.peerIdentities.isNotEmpty() }
                    assertEquals(listOf(NetworkPeerRoute("100.120.0.2", "DIRECT")), routed.routes)
                    assertEquals(listOf(NetworkPeerIdentity(peerId, "100.120.0.2", true)), routed.peerIdentities)
                    assertEquals(routed.routes, client.status().routes)
                    client.disconnect()
                    assertTrue(client.status().routes.isEmpty())
                    assertTrue(client.status().peerIdentities.isEmpty())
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
        val badIdentityDirectory = root.resolve("bad-identity-agent")
        NetworkService(badIdentityDirectory, "https://server.example", { fake(it, "invalid-identity") }).use { bad ->
            bad.configure(bad.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            bad.connect()
            val failed = await(bad) { it.state == "ERROR" }
            assertTrue(failed.peerIdentities.isEmpty())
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
        val abandonedKey = oldRun.resolve("enroll.key")
        Files.writeString(abandonedKey, "old-key")
        val starts = AtomicInteger()
        NetworkService(directory, "https://server.example", { request ->
            starts.incrementAndGet(); fake(request, "normal")
        }).use { service ->
            service.configure(service.snapshot().settings.copy(helperExecutable = fakeExecutable().toString()))
            assertContains(assertFailsWith<IOException> { service.connect() }.message.orEmpty(), "lease")
            assertEquals(0, starts.get())
            assertTrue(Files.exists(abandonedKey))
            Files.setLastModifiedTime(oldRun.resolve("lease"), FileTime.fromMillis(System.currentTimeMillis() - 30_000))
            service.connect()
            assertEquals("READY", await(service) { it.state == "READY" }.state)
            assertEquals(1, starts.get())
            assertFalse(Files.exists(abandonedKey))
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
