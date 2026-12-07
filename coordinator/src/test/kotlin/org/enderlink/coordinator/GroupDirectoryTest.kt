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
}
