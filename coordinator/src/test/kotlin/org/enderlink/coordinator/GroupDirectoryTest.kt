package org.enderlink.coordinator

import org.enderlink.network.iroh.IrohProfile
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GroupDirectoryTest {
    @TempDir lateinit var root: Path

    private fun id(name: String): String = IrohProfile.open(root.resolve(name)).use { it.id }

    @Test
    fun `only creator manages membership and shared groups determine allowed peers`() {
        val a = id("A"); val b = id("B"); val c = id("C")
        val file = root.resolve("server/groups.dat")
        var secondId = ""
        GroupDirectory(file).use { groups ->
            val first = groups.create(a, "Первый мир")
            assertFailsWith<IOException> { groups.invite(b, first.id, c) }
            groups.invite(a, first.id, b)
            assertTrue(groups.allowedPeers(a).isEmpty()) // Invitation does not grant network access.
            groups.accept(b, first.id)
            assertEquals(setOf(b), groups.allowedPeers(a))
            assertEquals(setOf(a), groups.allowedPeers(b))
            assertFailsWith<IOException> { groups.revoke(b, first.id, a) }
            assertFailsWith<IOException> { groups.accept(c, first.id) }

            val second = groups.create(b, "Вторая группа")
            secondId = second.id
            groups.invite(b, second.id, c)
            groups.accept(c, second.id)
            assertEquals(setOf(a, c), groups.allowedPeers(b))
            assertTrue(c !in groups.allowedPeers(a))
            groups.invite(b, second.id, a)
            groups.accept(a, second.id)
            groups.revoke(a, first.id, b)
            assertEquals(setOf(b, c), groups.allowedPeers(a)) // The second group still permits A ↔ B.
            assertFailsWith<IOException> { GroupDirectory(file) }
        }

        GroupDirectory(file).use { reopened ->
            assertEquals(setOf(a, c), reopened.allowedPeers(b))
            reopened.revoke(b, secondId, a)
            assertTrue(reopened.allowedPeers(a).isEmpty())
            assertEquals(setOf(b), reopened.allowedPeers(c))
            assertFailsWith<IOException> { reopened.leave(b, secondId) }
            reopened.delete(b, secondId)
        }
        GroupDirectory(file).use { assertTrue(it.allowedPeers(c).isEmpty()) }
    }

    @Test
    fun `declined invitation grants no access and damaged state is not replaced`() {
        val a = id("A"); val b = id("B")
        val file = root.resolve("groups.dat")
        GroupDirectory(file).use { groups ->
            val group = groups.create(a, "Сервер")
            groups.invite(a, group.id, b)
            groups.leave(b, group.id)
            assertTrue(groups.groupsFor(b).isEmpty())
            assertTrue(groups.allowedPeers(a).isEmpty())
            assertFailsWith<IOException> { groups.create(a, "  имя  ") }
        }
        val bytes = Files.readAllBytes(file)
        bytes[12] = (bytes[12].toInt() xor 1).toByte()
        Files.write(file, bytes)
        assertFailsWith<IOException> { GroupDirectory(file) }
        assertTrue(Files.readAllBytes(file).contentEquals(bytes))
    }

    @Test
    fun `policy failure blocks revocation and retries committed grants`() {
        val a = id("A"); val b = id("B")
        val file = root.resolve("groups.dat")
        val published = mutableListOf<String>()
        var fail = false
        var revokedBeforeDiskCommit = false
        val publisher = GroupPolicyPublisher { policy ->
            if (fail) throw IOException("Headscale unavailable")
            if (published.size == 2 && !policy.contains(HeadscaleGroupPolicy.username(b))) {
                revokedBeforeDiskCommit = Files.readAllBytes(file).toString(Charsets.ISO_8859_1).contains(b)
            }
            published += policy
        }
        GroupDirectory(file, publisher).use { groups ->
            assertEquals(1, published.size) // Startup publishes the closed policy.
            val group = groups.create(a, "Shared")
            groups.invite(a, group.id, b)
            assertEquals(1, published.size) // Invitations cannot open a route.

            fail = true
            assertFailsWith<GroupPolicyUnavailable> { groups.accept(b, group.id) }
            assertEquals(setOf(b), groups.allowedPeers(a)) // Durable grant waits for recovery.
            assertFailsWith<GroupPolicyUnavailable> { groups.ensurePolicyPublished() }
            fail = false
            groups.ensurePolicyPublished()
            assertEquals(2, published.size)
            assertTrue(published.last().contains(HeadscaleGroupPolicy.username(b)))

            fail = true
            assertFailsWith<GroupPolicyUnavailable> { groups.revoke(a, group.id, b) }
            assertEquals(setOf(b), groups.allowedPeers(a)) // No acknowledged revocation without ACL.
            fail = false
            groups.revoke(a, group.id, b)
            assertTrue(groups.allowedPeers(a).isEmpty())
            assertTrue(revokedBeforeDiskCommit)
            assertEquals(3, published.size)
            assertTrue(published.last().contains("el-policy-deny-sentinel@"))
        }
        GroupDirectory(file, publisher).use { groups ->
            assertTrue(groups.allowedPeers(a).isEmpty())
            assertEquals(4, published.size) // Restart reconciles policy from disk.
        }
    }

    @Test
    fun `failed startup policy publication releases group file lock`() {
        val file = root.resolve("groups.dat")
        assertFailsWith<GroupPolicyUnavailable> {
            GroupDirectory(file, GroupPolicyPublisher { throw IOException("Headscale unavailable") })
        }
        GroupDirectory(file).use { assertTrue(it.snapshot().isEmpty()) }
    }

    @Test
    fun `revoking an unpublished grant never opens a temporary route`() {
        val a = id("A"); val b = id("B")
        var failGrant = false
        val published = mutableListOf<String>()
        val publisher = GroupPolicyPublisher { policy ->
            if (failGrant && policy.contains(HeadscaleGroupPolicy.username(b)))
                throw IOException("Headscale unavailable")
            published += policy
        }
        GroupDirectory(root.resolve("groups.dat"), publisher).use { groups ->
            val group = groups.create(a, "Shared")
            groups.invite(a, group.id, b)
            failGrant = true
            assertFailsWith<GroupPolicyUnavailable> { groups.accept(b, group.id) }
            failGrant = false
            groups.revoke(a, group.id, b)
            assertTrue(groups.allowedPeers(a).isEmpty())
            assertTrue(published.none { it.contains(HeadscaleGroupPolicy.username(b)) })
        }
    }
}
