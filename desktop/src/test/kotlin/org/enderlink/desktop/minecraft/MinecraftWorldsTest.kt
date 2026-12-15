package org.enderlink.desktop.minecraft

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MinecraftWorldsTest {
    @TempDir lateinit var root: Path

    @Test
    fun `world list includes only immediate game folders and leaves saves unchanged`() {
        val saves = Files.createDirectory(root.resolve("saves"))
        val first = world(saves.resolve("Мир с пробелом"))
        val second = world(saves.resolve("Another World"))
        Files.createDirectory(saves.resolve("empty"))
        world(saves.resolve(".enderlink-sync/World.stage"))
        world(saves.resolve(".enderlink-hidden"))
        Files.writeString(saves.resolve("notes.txt"), "keep")
        val before = Files.walk(saves).use { it.toList().sorted() }
        assertEquals(listOf(second, first), MinecraftWorlds.list(saves))
        assertEquals(before, Files.walk(saves).use { it.toList().sorted() })
        assertTrue(MinecraftWorlds.list(root.resolve("missing")).isEmpty())
    }

    @Test
    fun `listing does not follow linked world folders or metadata files`() {
        val saves = Files.createDirectory(root.resolve("saves"))
        val outside = world(root.resolve("outside"))
        if (runCatching { Files.createSymbolicLink(saves.resolve("linked-world"), outside) }.isFailure) return
        val linkedLevel = Files.createDirectory(saves.resolve("linked-level"))
        Files.createSymbolicLink(linkedLevel.resolve("level.dat"), outside.resolve("level.dat"))
        assertTrue(MinecraftWorlds.list(saves).isEmpty())
    }

    private fun world(path: Path): Path = Files.createDirectories(path).also {
        Files.writeString(it.resolve("level.dat"), "world")
    }
}
