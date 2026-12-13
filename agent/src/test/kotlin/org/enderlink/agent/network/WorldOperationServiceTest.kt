package org.enderlink.agent.network

import org.enderlink.coordinator.CoordinatorService
import org.enderlink.network.iroh.IrohProfile
import org.enderlink.world.WorldRepository
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Timeout(20)
class WorldOperationServiceTest {
    @TempDir lateinit var root: Path

    @Test
    fun `agent API refuses transfer until virtual network is ready`() {
        val source = WorldRepository(root.resolve("source"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "first")
        source.publish(source.workingDirectory)
        val destination = root.resolve("destination")
        val sendState = root.resolve("send-agent")
        val receiveState = root.resolve("receive-agent")
        val noHelper: (NetworkLaunch) -> Process = { throw AssertionError("VPN helper should not start") }
        CoordinatorService.open(groupsPath = root.resolve("groups.db")).use { coordinator ->
            coordinator.start()
            val url = "http://127.0.0.1:${coordinator.port}"
            NetworkAgentServer(sendState) { NetworkService(sendState, "https://server.example", noHelper,
                NetworkGroups(root.resolve("send-profile"))) }.use { sendServer ->
            NetworkAgentServer(receiveState) { NetworkService(receiveState, "https://server.example", noHelper,
                NetworkGroups(root.resolve("receive-profile"))) }.use { receiveServer ->
                val sendThread = Thread(sendServer::serve).apply { start() }
                val receiveThread = Thread(receiveServer::serve).apply { start() }
                try {
                    NetworkAgentClient(sendState).use { sender ->
                        NetworkAgentClient(receiveState).use { receiver ->
                            sender.configure(sender.status().settings.copy(coordinatorUrl = url))
                            receiver.configure(receiver.status().settings.copy(coordinatorUrl = url))
                            val created = sender.groups("create", name = "Friends")
                            val groupId = created.result.groups.single().id
                            val receiverId = receiver.groups("list").ownId
                            sender.groups("invite", groupId, receiverId)
                            receiver.groups("accept", groupId)
                            val port = ServerSocket(0).use { it.localPort }
                            assertFailsWith<java.io.IOException> { receiver.worldStartReceive(destination, port, "127.0.0.1") }
                            assertFailsWith<java.io.IOException> { sender.worldStartSend(root.resolve("source"), "127.0.0.1", port, receiverId) }
                            assertEquals("IDLE", receiver.worldStatus().state)
                        }
                    }
                } finally {
                    sendServer.close(); receiveServer.close()
                    sendThread.join(2000); receiveThread.join(2000)
                }
            }
        }
        }
    }

    @Test
    fun `signed transfer waits for approval and activates verified world`() {
        val source = WorldRepository(root.resolve("source"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "first")
        source.publish(source.workingDirectory)
        val destination = root.resolve("destination")
        val senderId = IrohProfile.open(root.resolve("sender-profile")).use { it.id }
        val receiverId = IrohProfile.open(root.resolve("receiver-profile")).use { it.id }
        WorldOperationService(credentials(root.resolve("receiver-profile"), senderId)).use { receiver ->
            WorldOperationService(credentials(root.resolve("sender-profile"), receiverId)).use { sender ->
                val port = ServerSocket(0).use { it.localPort }
                val receiving = receiver.receive(destination, "127.0.0.1", port)
                await(receiver) { it.phase == "LISTENING" }
                val sending = sender.send(root.resolve("source"), "127.0.0.1", port, receiverId)
                assertFailsWith<java.io.IOException> { sender.send(root.resolve("source"), "127.0.0.1", port, receiverId) }
                val pending = await(receiver) { it.state == "WAITING_APPROVAL" }
                assertEquals(receiving.operationId, pending.operationId)
                assertEquals(senderId, pending.peerId)
                assertEquals(source.current()?.versionId, pending.incoming?.versionId)
                receiver.approve(receiving.operationId, true)
                assertEquals("SUCCEEDED", await(receiver) { it.state in setOf("SUCCEEDED", "FAILED") }.state)
                assertEquals("SUCCEEDED", await(sender) { it.state in setOf("SUCCEEDED", "FAILED") }.state)
                assertEquals(sending.operationId, sender.snapshot().operationId)
                assertEquals(source.current()?.versionId, WorldRepository(destination).current()?.versionId)
                assertTrue(Files.isRegularFile(destination.resolve("world/level.dat")))
            }
        }
    }

    @Test
    fun `declined world leaves receiver repository without an active version`() {
        val source = WorldRepository(root.resolve("source"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "first")
        source.publish(source.workingDirectory)
        val destination = root.resolve("destination")
        val senderId = IrohProfile.open(root.resolve("sender-profile")).use { it.id }
        val receiverId = IrohProfile.open(root.resolve("receiver-profile")).use { it.id }
        WorldOperationService(credentials(root.resolve("receiver-profile"), senderId)).use { receiver ->
            WorldOperationService(credentials(root.resolve("sender-profile"), receiverId)).use { sender ->
                val port = ServerSocket(0).use { it.localPort }
                val receiving = receiver.receive(destination, "127.0.0.1", port)
                await(receiver) { it.phase == "LISTENING" }
                sender.send(root.resolve("source"), "127.0.0.1", port, receiverId)
                await(receiver) { it.state == "WAITING_APPROVAL" }
                receiver.approve(receiving.operationId, false)
                assertEquals("FAILED", await(receiver) { it.state == "FAILED" }.state)
                assertEquals("FAILED", await(sender) { it.state == "FAILED" }.state)
                assertEquals(null, WorldRepository(destination).current())
            }
        }
    }

    @Test
    fun `approval timeout closes transfer without activating incoming world`() {
        val source = WorldRepository(root.resolve("source"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "first")
        source.publish(source.workingDirectory)
        val destination = root.resolve("destination")
        val senderId = IrohProfile.open(root.resolve("sender-profile")).use { it.id }
        val receiverId = IrohProfile.open(root.resolve("receiver-profile")).use { it.id }
        WorldOperationService(credentials(root.resolve("receiver-profile"), senderId), approvalTimeoutMillis = 200).use { receiver ->
            WorldOperationService(credentials(root.resolve("sender-profile"), receiverId)).use { sender ->
                val port = ServerSocket(0).use { it.localPort }
                receiver.receive(destination, "127.0.0.1", port)
                await(receiver) { it.phase == "LISTENING" }
                sender.send(root.resolve("source"), "127.0.0.1", port, receiverId)
                val failed = await(receiver) { it.state == "FAILED" }
                assertTrue(failed.error.contains("Время подтверждения"))
                assertEquals("FAILED", await(sender) { it.state == "FAILED" }.state)
                assertEquals(null, WorldRepository(destination).current())
            }
        }
    }

    @Test
    fun `wrong receiver ID and revoked membership prevent transfer`() {
        val source = WorldRepository(root.resolve("source"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "first")
        source.publish(source.workingDirectory)
        val destination = root.resolve("destination")
        val senderId = IrohProfile.open(root.resolve("sender-profile")).use { it.id }
        val receiverId = IrohProfile.open(root.resolve("receiver-profile")).use { it.id }
        val otherId = IrohProfile.open(root.resolve("other-profile")).use { it.id }
        WorldOperationService(credentials(root.resolve("receiver-profile"), senderId)).use { receiver ->
            WorldOperationService(credentials(root.resolve("sender-profile"), otherId)).use { sender ->
                val port = ServerSocket(0).use { it.localPort }
                receiver.receive(destination, "127.0.0.1", port)
                await(receiver) { it.phase == "LISTENING" }
                sender.send(root.resolve("source"), "127.0.0.1", port, otherId)
                assertEquals("FAILED", await(sender) { it.state == "FAILED" }.state)
                assertEquals("FAILED", await(receiver) { it.state == "FAILED" }.state)
            }
        }
        WorldOperationService(credentials(root.resolve("receiver-profile"), "")).use { receiver ->
            WorldOperationService(credentials(root.resolve("sender-profile"), receiverId)).use { sender ->
                val port = ServerSocket(0).use { it.localPort }
                receiver.receive(destination, "127.0.0.1", port)
                await(receiver) { it.phase == "LISTENING" }
                sender.send(root.resolve("source"), "127.0.0.1", port, receiverId)
                assertEquals("FAILED", await(receiver) { it.state == "FAILED" }.state)
                assertEquals("FAILED", await(sender) { it.state == "FAILED" }.state)
                assertEquals(null, WorldRepository(destination).current())
            }
        }
    }

    @Test
    fun `cancel while awaiting approval keeps active world unchanged`() {
        val source = WorldRepository(root.resolve("source"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "first")
        source.publish(source.workingDirectory)
        val destination = root.resolve("destination")
        val senderId = IrohProfile.open(root.resolve("sender-profile")).use { it.id }
        val receiverId = IrohProfile.open(root.resolve("receiver-profile")).use { it.id }
        WorldOperationService(credentials(root.resolve("receiver-profile"), senderId)).use { receiver ->
            WorldOperationService(credentials(root.resolve("sender-profile"), receiverId)).use { sender ->
                val port = ServerSocket(0).use { it.localPort }
                val receiving = receiver.receive(destination, "127.0.0.1", port)
                await(receiver) { it.phase == "LISTENING" }
                sender.send(root.resolve("source"), "127.0.0.1", port, receiverId)
                await(receiver) { it.state == "WAITING_APPROVAL" }
                receiver.cancel(receiving.operationId)
                assertEquals("CANCELLED", await(receiver) { it.state == "CANCELLED" }.state)
                assertEquals("FAILED", await(sender) { it.state == "FAILED" }.state)
                assertEquals(null, WorldRepository(destination).current())
            }
        }
    }

    @Test
    fun `agent restart restores completed transfer and reports interrupted transfer`() {
        val journal = root.resolve("world-operation.json")
        val senderId = IrohProfile.open(root.resolve("sender-profile")).use { it.id }
        val credentials = credentials(root.resolve("receiver-profile"), senderId)
        val completed = WorldOperationSnapshot(5, "completed", "SUCCEEDED", "RECEIVE", "COMPLETE", 12, 12,
            repository = root.resolve("destination").toString())
        writePrivateJson(journal, completed)
        WorldOperationService(credentials, journal = journal).use { service ->
            assertEquals(completed, service.snapshot())
        }
        writePrivateJson(journal, completed.copy(sequence = 6, operationId = "interrupted", state = "WAITING_APPROVAL"))
        WorldOperationService(credentials, journal = journal).use { service ->
            val restored = service.snapshot()
            assertEquals("FAILED", restored.state)
            assertEquals("interrupted", restored.operationId)
            assertEquals(completed.repository, restored.repository)
            assertTrue(restored.error.contains("перезапущен"))
        }
    }

    @Test
    fun `local API publishes a closed save and installs the verified version`() {
        val source = Files.createDirectories(root.resolve("source"))
        Files.writeString(source.resolve("level.dat"), "agent-owned world")
        val state = root.resolve("agent-state")
        val noHelper: (NetworkLaunch) -> Process = { throw AssertionError("VPN helper should not start") }
        NetworkAgentServer(state) { NetworkService(state, "https://server.example", noHelper,
            NetworkGroups(root.resolve("profile"))) }.use { server ->
            val thread = Thread(server::serve).apply { start() }
            try {
                NetworkAgentClient(state).use { client ->
                    val repository = root.resolve("repository")
                    val published = client.worldStartLocal(WorldLocalOperation("PUBLISH", repository.toString(), source = source.toString()))
                    val version = await(client) { it.operationId == published.operationId && it.state in setOf("SUCCEEDED", "FAILED") }
                    assertEquals("SUCCEEDED", version.state, version.error)
                    assertEquals(WorldRepository(repository).current()?.versionId, version.versionId)
                    val installed = client.worldStartLocal(WorldLocalOperation("INSTALL", repository.toString(),
                        saves = root.resolve("saves").toString(), name = "World"))
                    val result = await(client) { it.operationId == installed.operationId && it.state in setOf("SUCCEEDED", "FAILED") }
                    assertEquals("SUCCEEDED", result.state, result.error)
                    assertEquals("agent-owned world", Files.readString(Path.of(result.directory).resolve("level.dat")))
                    Files.writeString(Path.of(result.directory).resolve("level.dat"), "local edits")
                    val retry = client.worldStartLocal(WorldLocalOperation("INSTALL", repository.toString(),
                        saves = root.resolve("saves").toString(), name = "World"))
                    assertEquals("FAILED", await(client) { it.operationId == retry.operationId && it.state == "FAILED" }.state)
                    assertEquals("local edits", Files.readString(Path.of(result.directory).resolve("level.dat")))
                }
            } finally { server.close(); thread.join(2000) }
        }
    }

    @Test
    fun `plain TCP transfer through agent requires approval and preserves world`() {
        val source = WorldRepository(root.resolve("source-repo"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "plain TCP")
        source.publish(source.workingDirectory)
        val senderId = IrohProfile.open(root.resolve("sender-profile")).use { it.id }
        val receiverId = IrohProfile.open(root.resolve("receiver-profile")).use { it.id }
        WorldOperationService(credentials(root.resolve("receiver-profile"), senderId)).use { receiver ->
            WorldOperationService(credentials(root.resolve("sender-profile"), receiverId)).use { sender ->
                val destination = root.resolve("receiver-repo")
                val port = ServerSocket(0).use { it.localPort }
                receiver.receiveTcp(destination, "127.0.0.1", port)
                await(receiver) { it.phase == "LISTENING" }
                sender.sendTcp(root.resolve("source-repo"), "127.0.0.1", port)
                val pending = await(receiver) { it.state == "WAITING_APPROVAL" }
                assertEquals(source.current()?.versionId, pending.incoming?.versionId)
                receiver.approve(pending.operationId, true)
                assertEquals("SUCCEEDED", await(receiver) { it.state in setOf("SUCCEEDED", "FAILED") }.state)
                assertEquals("SUCCEEDED", await(sender) { it.state in setOf("SUCCEEDED", "FAILED") }.state)
                assertEquals("plain TCP", Files.readString(destination.resolve("world/level.dat")))
            }
        }
    }

    @Test
    fun `two local API agents exchange a world over plain TCP`() {
        val source = WorldRepository(root.resolve("tcp-source"))
        Files.createDirectories(source.workingDirectory)
        Files.writeString(source.workingDirectory.resolve("level.dat"), "agent TCP")
        source.publish(source.workingDirectory)
        val senderState = root.resolve("sender-state")
        val receiverState = root.resolve("receiver-state")
        val noHelper: (NetworkLaunch) -> Process = { throw AssertionError("VPN helper should not start") }
        NetworkAgentServer(senderState) { NetworkService(senderState, "https://server.example", noHelper,
            NetworkGroups(root.resolve("tcp-sender-profile"))) }.use { senderServer ->
            NetworkAgentServer(receiverState) { NetworkService(receiverState, "https://server.example", noHelper,
                NetworkGroups(root.resolve("tcp-receiver-profile"))) }.use { receiverServer ->
                val senderThread = Thread(senderServer::serve).apply { start() }
                val receiverThread = Thread(receiverServer::serve).apply { start() }
                try {
                    NetworkAgentClient(senderState).use { sender ->
                        NetworkAgentClient(receiverState).use { receiver ->
                            val port = ServerSocket(0).use { it.localPort }
                            val destination = root.resolve("tcp-destination")
                            receiver.worldStartTcpReceive(destination, port, "127.0.0.1")
                            await(receiver) { it.phase == "LISTENING" }
                            sender.worldStartTcpSend(root.resolve("tcp-source"), "127.0.0.1", port)
                            val pending = await(receiver) { it.state == "WAITING_APPROVAL" }
                            receiver.worldApprove(pending.operationId, true)
                            assertEquals("SUCCEEDED", await(receiver) { it.state in setOf("SUCCEEDED", "FAILED") }.state)
                            assertEquals("SUCCEEDED", await(sender) { it.state in setOf("SUCCEEDED", "FAILED") }.state)
                            assertEquals("agent TCP", Files.readString(destination.resolve("world/level.dat")))
                        }
                    }
                } finally {
                    senderServer.close(); receiverServer.close()
                    senderThread.join(2000); receiverThread.join(2000)
                }
            }
        }
    }

    private fun credentials(path: Path, allowed: String) = object : WorldPeerCredentials {
        override fun ownId() = IrohProfile.open(path).use { it.id }
        override fun sign(payload: ByteArray) = IrohProfile.open(path).use { it.signProof(payload) }
        override fun allows(peerId: String) = peerId == allowed
    }

    private fun await(service: WorldOperationService, predicate: (WorldOperationSnapshot) -> Boolean): WorldOperationSnapshot {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8)
        var current = service.snapshot()
        while (!predicate(current) && System.nanoTime() < deadline) current = service.watch(current.sequence)
        assertTrue(predicate(current), "Unexpected world operation: $current")
        return current
    }

    private fun await(client: NetworkAgentClient, predicate: (WorldOperationSnapshot) -> Boolean): WorldOperationSnapshot {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8)
        var current = client.worldStatus()
        while (!predicate(current) && System.nanoTime() < deadline) current = client.worldWatch(current.sequence)
        assertTrue(predicate(current), "Unexpected world operation: $current")
        return current
    }
}
