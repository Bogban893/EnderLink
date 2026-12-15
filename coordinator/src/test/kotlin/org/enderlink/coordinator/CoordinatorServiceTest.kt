package org.enderlink.coordinator

import org.enderlink.network.discovery.DiscoveryClient
import org.enderlink.network.discovery.DiscoveryProtocol
import org.enderlink.network.discovery.DiscoveryRequest
import org.enderlink.network.discovery.Presence
import org.enderlink.network.groups.GroupClient
import org.enderlink.network.groups.GroupChatClient
import org.enderlink.network.groups.GroupChatProtocol
import org.enderlink.network.groups.GroupChatRequest
import org.enderlink.network.groups.GroupChatSigner
import org.enderlink.network.groups.GroupProtocol
import org.enderlink.network.groups.GroupRequest
import org.enderlink.network.groups.EnrollmentClient
import org.enderlink.network.groups.EnrollmentProtocol
import org.enderlink.network.groups.EnrollmentRequest
import org.enderlink.network.groups.NavigatorConfiguration
import org.enderlink.network.groups.NavigatorClient
import org.enderlink.network.iroh.IrohProfile
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import java.io.IOException

class CoordinatorServiceTest {
    @TempDir lateinit var root: Path

    @Test
    fun `navigator publishes only configured public connection parameters`() {
        val config = NavigatorConfiguration("https://network.example", "100.100.0.0/16")
        CoordinatorService.open(configuration = config).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            HttpClient.newHttpClient().use { http ->
                assertEquals(config, NavigatorClient(base, http).configuration())
                val response = http.send(HttpRequest.newBuilder(base.resolve("network-config"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding())
                assertEquals(405, response.statusCode())
            }
        }
        CoordinatorService.open().use { service ->
            service.start()
            HttpClient.newHttpClient().use { http ->
                assertFailsWith<IOException> { NavigatorClient(URI("http://127.0.0.1:${service.port}/"), http).configuration() }
            }
        }
    }

    @Test
    fun `password join grants membership and enrollment while wrong passwords and guesses fail`() {
        val now = AtomicLong(1_000_000)
        val issued = mutableListOf<String>()
        CoordinatorService.open(now = now::get, groupsPath = root.resolve("groups.dat"),
            policyPublisher = GroupPolicyPublisher {},
            enrollmentProvider = EnrollmentProvider { issued += it; "tskey-auth-test" }).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            val client = GroupClient(base)
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    val group = client.create(a, "Friends", "secret").groups.single()
                    assertFailsWith<IOException> { client.join(b, group.id, "wrong") }
                    assertTrue(client.list(b).groups.isEmpty())
                    assertFailsWith<IOException> { EnrollmentClient(base).requestKey(b) }
                    assertTrue(issued.isEmpty())
                    val joined = client.join(b, group.id, "secret")
                    assertEquals(setOf(a.id), joined.allowedPeers)
                    assertEquals("tskey-auth-test", EnrollmentClient(base).requestKey(b))
                    client.revoke(a, group.id, b.id)
                    assertFailsWith<IOException> { client.join(b, group.id, "secret") }
                    assertTrue(client.list(b).groups.isEmpty())
                    repeat(7) { assertFailsWith<IOException> { client.join(b, group.id, "wrong") } }
                    assertTrue(assertFailsWith<IOException> { client.join(b, group.id, "secret") }.message.orEmpty().contains("429"))
                    now.addAndGet(60_001)
                    client.invite(a, group.id, b.id)
                    assertTrue(client.join(b, group.id, "secret").groups.single().accepted)
                }
            }
        }
    }

    @Test
    fun `health is a process check and group creation is rate limited per signed ID`() {
        val now = AtomicLong(1_000_000)
        CoordinatorService.open(now = now::get, groupsPath = root.resolve("groups.dat")).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            val http = HttpClient.newHttpClient()
            val health = http.send(HttpRequest.newBuilder(base.resolve("health")).GET().build(),
                HttpResponse.BodyHandlers.ofString())
            assertEquals(200, health.statusCode())
            assertEquals("ok", health.body())
            val wrongMethod = http.send(HttpRequest.newBuilder(base.resolve("health"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding())
            assertEquals(405, wrongMethod.statusCode())
            IrohProfile.open(root.resolve("A")).use { profile ->
                val client = GroupClient(base)
                repeat(10) { client.create(profile, "Group $it") }
                val error = assertFailsWith<IOException> { client.create(profile, "Limit") }
                assertTrue(error.message.orEmpty().contains("429"))
                assertEquals(10, client.list(profile).groups.size)
                now.addAndGet(3_600_001)
                assertEquals(11, client.create(profile, "After window").groups.size)
            }
        }
    }

    @Test
    fun `chat delivers only to active members of the selected group and waits for acknowledgement`() {
        CoordinatorService.open(groupsPath = root.resolve("groups.dat")).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    IrohProfile.open(root.resolve("C")).use { c ->
                        val groups = GroupClient(base)
                        val ab = groups.create(a, "AB").groups.single().id
                        groups.invite(a, ab, b.id); groups.accept(b, ab)
                        val bc = groups.create(b, "BC").groups.first { it.name == "BC" }.id
                        groups.invite(b, bc, c.id); groups.accept(c, bc)
                        fun client(profile: IrohProfile) = GroupChatClient(base, GroupChatSigner { nonce, operation, groupId, text, ack ->
                            val payload = GroupChatProtocol.encode(GroupChatRequest(operation, nonce, profile.id, groupId, text, ack))
                            GroupChatProtocol.signed(payload, profile.signProof(payload))
                        })
                        val alice = client(a); val bob = client(b); val carol = client(c)
                        assertFailsWith<IOException> { carol.send(ab, "Не моя группа") }
                        assertTrue(bob.poll().isEmpty()) // Establish a short-lived online session.
                        val received = java.util.concurrent.CopyOnWriteArrayList<org.enderlink.network.groups.GroupChatMessage>()
                        val executor = Executors.newSingleThreadExecutor()
                        val running = java.util.concurrent.atomic.AtomicBoolean(true)
                        val receiver = executor.submit {
                            var ack = emptyList<String>()
                            while (running.get()) {
                                val messages = bob.poll(ack)
                                received.addAll(messages)
                                ack = messages.map { it.id }
                            }
                        }
                        try {
                            assertTrue(carol.poll().isEmpty()) // C is online in BC before the AB send.
                            val first = alice.send(ab, "hello AB")
                            assertEquals(1, first.delivered)
                            assertEquals(1, first.online)
                            assertTrue(carol.poll().isEmpty()) // C is online in BC, but cannot read AB.
                            val second = carol.send(bc, "hello BC")
                            assertEquals(1, second.delivered)
                            assertEquals(setOf(ab, bc), received.map { it.groupId }.toSet())
                            assertTrue(alice.poll().isEmpty())
                            groups.revoke(a, ab, b.id)
                            assertFailsWith<IOException> { alice.send(ab, "после исключения") }
                            assertEquals(setOf(c.id), groups.list(b).allowedPeers)
                            assertEquals(1, carol.send(bc, "BC остаётся").delivered)
                        } finally {
                            running.set(false); receiver.cancel(true); executor.shutdownNow()
                            executor.awaitTermination(5, TimeUnit.SECONDS)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `chat rejects forged signatures and replayed requests`() {
        CoordinatorService.open(groupsPath = root.resolve("groups.dat")).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            val http = HttpClient.newHttpClient()
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    val groupId = GroupClient(base).create(a, "A").groups.single().id
                    fun challenge() = http.send(HttpRequest.newBuilder(base.resolve("challenge")).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray()).body()
                    fun post(body: ByteArray) = http.send(HttpRequest.newBuilder(base.resolve("chat"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                        HttpResponse.BodyHandlers.ofByteArray()).statusCode()
                    val forged = GroupChatProtocol.encode(GroupChatRequest(GroupChatRequest.Operation.SEND,
                        challenge(), a.id, groupId, "forged"))
                    assertEquals(400, post(GroupChatProtocol.signed(forged, b.signProof(forged))))
                    val valid = GroupChatProtocol.encode(GroupChatRequest(GroupChatRequest.Operation.SEND,
                        challenge(), a.id, groupId, "hello"))
                    val signed = GroupChatProtocol.signed(valid, a.signProof(valid))
                    assertEquals(409, post(signed)) // No active recipient; no offline queue.
                    assertEquals(401, post(signed))
                }
            }
        }
    }

    @Test
    fun `only signed allowed friends see fresh addresses and readiness`() {
        val now = AtomicLong(1_000_000)
        CoordinatorService.open(now = now::get).use { service ->
            service.start()
            val client = DiscoveryClient(URI("http://127.0.0.1:${service.port}/"))
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    IrohProfile.open(root.resolve("C")).use { c ->
                        a.add("B", b.id)
                        b.add("A", a.id)
                        client.register(a, "https://relay.example", listOf("127.0.0.1:12345"), true)
                        client.register(b, null, emptyList(), false)
                        client.register(c, null, emptyList(), false)
                        val visible = client.lookup(b, a.id)
                        assertEquals(Presence.ONLINE, visible.presence)
                        assertEquals(true, visible.record?.ready)
                        assertEquals(listOf("127.0.0.1:12345"), visible.record?.directAddresses)
                        assertEquals(Presence.UNKNOWN, client.lookup(c, a.id).presence)
                        now.addAndGet(61_000)
                        client.register(b, null, emptyList(), false)
                        val stale = client.lookup(b, a.id)
                        assertEquals(Presence.OFFLINE, stale.presence)
                        assertNull(stale.record?.relay)
                        assertEquals(emptyList(), stale.record?.directAddresses)
                        now.addAndGet(24 * 60 * 60 * 1_000L)
                        client.register(b, null, emptyList(), false)
                        assertEquals(Presence.UNKNOWN, client.lookup(b, a.id).presence)
                    }
                }
            }
        }
    }

    @Test
    fun `signature and one use challenge prevent impersonation and replay`() {
        CoordinatorService.open().use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            val http = HttpClient.newHttpClient()
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    fun challenge(): ByteArray = http.send(HttpRequest.newBuilder(base.resolve("challenge")).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray()).body()
                    fun post(body: ByteArray): Int = http.send(HttpRequest.newBuilder(base.resolve("register"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                        HttpResponse.BodyHandlers.ofByteArray()).statusCode()
                    val forged = DiscoveryProtocol.encode(DiscoveryRequest(DiscoveryRequest.Operation.REGISTER, challenge(), a.id))
                    assertEquals(400, post(DiscoveryProtocol.signed(forged, b.signProof(forged))))
                    val valid = DiscoveryProtocol.encode(DiscoveryRequest(DiscoveryRequest.Operation.REGISTER, challenge(), a.id))
                    val signed = DiscoveryProtocol.signed(valid, a.signProof(valid))
                    assertEquals(200, post(signed))
                    assertEquals(401, post(signed))
                    assertTrue(valid.isNotEmpty())
                }
            }
        }
    }

    @Test
    fun `group API persists accepted membership and only creator changes it`() {
        val groupsPath = root.resolve("server/groups.dat")
        IrohProfile.open(root.resolve("A")).use { a ->
            IrohProfile.open(root.resolve("B")).use { b ->
                IrohProfile.open(root.resolve("C")).use { c ->
                    lateinit var groupId: String
                    CoordinatorService.open(groupsPath = groupsPath).use { service ->
                        service.start()
                        val client = GroupClient(URI("http://127.0.0.1:${service.port}/"))
                        groupId = client.create(a, "Наши миры").groups.single().id
                        assertFailsWith<IOException> { client.invite(b, groupId, c.id) }
                        client.invite(a, groupId, b.id)
                        val invitation = client.list(b).groups.single()
                        assertEquals(false, invitation.accepted)
                        assertTrue(invitation.members.isEmpty())
                        assertTrue(invitation.invited.isEmpty())
                        assertTrue(client.list(a).allowedPeers.isEmpty())
                        client.accept(b, groupId)
                        assertEquals(setOf(b.id), client.list(a).allowedPeers)
                        assertEquals(setOf(a.id), client.list(b).allowedPeers)
                        assertTrue(client.list(c).groups.isEmpty())
                    }
                    CoordinatorService.open(groupsPath = groupsPath).use { service ->
                        service.start()
                        val client = GroupClient(URI("http://127.0.0.1:${service.port}/"))
                        assertEquals(setOf(a.id), client.list(b).allowedPeers)
                        client.revoke(a, groupId, b.id)
                        assertTrue(client.list(b).groups.isEmpty())
                        assertTrue(client.list(a).allowedPeers.isEmpty())
                    }
                }
            }
        }
    }

    @Test
    fun `group API rejects forged signature replay and old protocol`() {
        CoordinatorService.open(groupsPath = root.resolve("groups.dat")).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            val http = HttpClient.newHttpClient()
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    fun challenge(): ByteArray = http.send(HttpRequest.newBuilder(base.resolve("challenge")).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray()).body()
                    fun post(body: ByteArray): Int = http.send(HttpRequest.newBuilder(base.resolve("groups"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                        HttpResponse.BodyHandlers.ofByteArray()).statusCode()
                    val payload = GroupProtocol.encode(GroupRequest(GroupRequest.Operation.CREATE, challenge(), a.id,
                        name = "Группа"))
                    assertEquals(400, post(GroupProtocol.signed(payload, b.signProof(payload))))
                    val valid = GroupProtocol.signed(payload, a.signProof(payload))
                    assertEquals(200, post(valid))
                    assertEquals(401, post(valid))
                    val legacy = DiscoveryProtocol.encode(DiscoveryRequest(DiscoveryRequest.Operation.REGISTER, challenge(), a.id))
                    assertEquals(400, post(GroupProtocol.signed(legacy, a.signProof(legacy))))
                }
            }
        }
    }

    @Test
    fun `group API reports policy outage and reconciles after recovery`() {
        var fail = false
        val publisher = GroupPolicyPublisher { if (fail) throw IOException("Headscale unavailable") }
        CoordinatorService.open(groupsPath = root.resolve("groups.dat"), policyPublisher = publisher).use { service ->
            service.start()
            val client = GroupClient(URI("http://127.0.0.1:${service.port}/"))
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    val group = client.create(a, "Shared").groups.single()
                    client.invite(a, group.id, b.id)
                    fail = true
                    assertTrue(assertFailsWith<IOException> { client.accept(b, group.id) }.message!!.contains("503"))
                    fail = false
                    assertEquals(setOf(a.id), client.list(b).allowedPeers)
                    fail = true
                    assertTrue(assertFailsWith<IOException> { client.revoke(a, group.id, b.id) }.message!!.contains("503"))
                    fail = false
                    assertEquals(setOf(a.id), client.list(b).allowedPeers)
                    client.revoke(a, group.id, b.id)
                    assertTrue(client.list(b).groups.isEmpty())
                }
            }
        }
    }

    @Test
    fun `enrollment requires accepted membership signed ID and one use challenge`() {
        val issued = mutableListOf<String>()
        val provider = EnrollmentProvider { id -> issued.add(id); "tskey-auth-test" }
        CoordinatorService.open(groupsPath = root.resolve("groups.dat"),
            policyPublisher = GroupPolicyPublisher { }, enrollmentProvider = provider).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            val http = HttpClient.newHttpClient()
            val groups = GroupClient(base)
            val enrollment = EnrollmentClient(base)
            IrohProfile.open(root.resolve("A")).use { a ->
                IrohProfile.open(root.resolve("B")).use { b ->
                    IrohProfile.open(root.resolve("C")).use { c ->
                        val groupId = groups.create(a, "Shared").groups.single().id
                        groups.invite(a, groupId, b.id)
                        assertTrue(assertFailsWith<IOException> { enrollment.requestKey(b) }.message!!.contains("403"))
                        assertTrue(assertFailsWith<IOException> { enrollment.requestKey(c) }.message!!.contains("403"))
                        assertTrue(issued.isEmpty())
                        groups.accept(b, groupId)
                        assertEquals("tskey-auth-test", enrollment.requestKey(b))
                        assertEquals(listOf(b.id), issued)
                        fun challenge(): ByteArray = http.send(HttpRequest.newBuilder(base.resolve("challenge")).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray()).body()
                        fun post(body: ByteArray): Int = http.send(HttpRequest.newBuilder(base.resolve("enroll"))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                            HttpResponse.BodyHandlers.ofByteArray()).statusCode()
                        val forged = EnrollmentProtocol.encode(EnrollmentRequest(challenge(), b.id))
                        assertEquals(400, post(EnrollmentProtocol.signed(forged, c.signProof(forged))))
                        val payload = EnrollmentProtocol.encode(EnrollmentRequest(challenge(), a.id))
                        val signed = EnrollmentProtocol.signed(payload, a.signProof(payload))
                        assertEquals(200, post(signed))
                        assertEquals(401, post(signed))
                        assertEquals("tskey-auth-test", enrollment.requestKey(b))
                        assertEquals("tskey-auth-test", enrollment.requestKey(b))
                        assertTrue(assertFailsWith<IOException> { enrollment.requestKey(b) }.message!!.contains("429"))
                        groups.revoke(a, groupId, b.id)
                        assertTrue(assertFailsWith<IOException> { enrollment.requestKey(b) }.message!!.contains("403"))
                    }
                }
            }
        }
    }

    @Test
    fun `enrollment hides provider failures and requires live policy`() {
        assertFailsWith<IllegalArgumentException> {
            CoordinatorService.open(groupsPath = root.resolve("groups.dat"),
                enrollmentProvider = EnrollmentProvider { "unused" })
        }
        CoordinatorService.open(groupsPath = root.resolve("groups.dat"),
            policyPublisher = GroupPolicyPublisher { },
            enrollmentProvider = EnrollmentProvider { throw IOException("private-headscale-detail") }).use { service ->
            service.start()
            val base = URI("http://127.0.0.1:${service.port}/")
            IrohProfile.open(root.resolve("A")).use { a ->
                GroupClient(base).create(a, "Shared")
                val error = assertFailsWith<IOException> { EnrollmentClient(base).requestKey(a) }
                assertTrue(error.message!!.contains("503"))
                assertTrue(!error.message!!.contains("private-headscale-detail"))
            }
        }
    }
}
