package org.enderlink.desktop.minecraft

import org.enderlink.world.WorldRepository
import org.enderlink.world.PlayerDataInspector
import org.enderlink.world.WorldScanner
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.DataOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MinecraftSavesTest {
    @TempDir lateinit var root: Path

    @Test
    fun `publication baseline remains compatible with unchanged format one repositories`() {
        val saves = Files.createDirectory(root.resolve("saves"))
        val source = Files.createDirectory(saves.resolve("World"))
        val bytes = "legacy world".toByteArray()
        Files.write(source.resolve("level.dat"), bytes)
        val manifest = WorldScanner.scan(source, UUID.randomUUID().toString(), formatVersion = 1)
        val repo = WorldRepository(root.resolve("repository"))
        repo.record(manifest)
        for (ref in manifest.objects()) repo.storeObject(ref, bytes.inputStream())
        repo.activate(manifest)
        assertEquals(manifest.versionId, MinecraftSaves.publish(repo, source, saves).versionId)
        assertEquals(1, repo.current()?.formatVersion)
        assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(repo, saves).single().state)
    }

    @Test
    fun `played worlds can repeatedly return to the same folders after publication`() {
        val a = WorldRepository(root.resolve("repository-a"))
        val b = WorldRepository(root.resolve("repository-b"))
        val savesA = Files.createDirectories(root.resolve("minecraft-a/saves"))
        val savesB = root.resolve("minecraft-b/saves")
        val atA = Files.createDirectory(savesA.resolve("World"))
        Files.writeString(atA.resolve("level.dat"), "initial")
        val worldId = MinecraftSaves.publish(a, atA, savesA).worldId
        assertFalse(Files.exists(atA.resolve("session.lock")), "Publishing leaves the source unchanged")
        assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(a, savesA).single().state)
        repeat(3) { cycle ->
            val fromA = requireNotNull(a.current())
            b.importFrom(a, fromA)
            b.activate(fromA)
            val atB = MinecraftSaves.install(b, savesB, "World").directory
            Files.writeString(atB.resolve("level.dat"), "B played $cycle")
            val fromB = MinecraftSaves.publish(b, atB, savesB)
            assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(b, savesB).single().state)
            a.importFrom(b, fromB)
            a.activate(fromB)
            assertEquals(atA, MinecraftSaves.install(a, savesA, "World").directory)
            assertEquals("B played $cycle", Files.readString(atA.resolve("level.dat")))
            Files.writeString(atA.resolve("level.dat"), "A played $cycle")
            MinecraftSaves.publish(a, atA, savesA)
            assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(a, savesA).single().state)
            assertEquals(worldId, a.current()?.worldId)
        }
        assertTrue(a.versions().size >= 7)
        assertFalse(Files.exists(savesA.resolve(".enderlink-sync/World.properties")))
        assertFalse(Files.exists(savesB.resolve(".enderlink-sync/World.properties")))
        assertTrue(MinecraftSaves.tracks(a, savesA, "World"))
        Files.writeString(atA.resolve("level.dat"), "new unpublished play")
        assertFailsWith<IOException> { MinecraftSaves.install(a, savesA, "World") }
        assertEquals("new unpublished play", Files.readString(atA.resolve("level.dat")))
    }

    @Test
    fun `same folder names in different Minecraft installations have separate local baselines`() {
        val repo = repository()
        val firstSaves = root.resolve("first/saves")
        val secondSaves = root.resolve("second/saves")
        val first = MinecraftSaves.install(repo, firstSaves, "World").directory
        val second = MinecraftSaves.install(repo, secondSaves, "World").directory
        Files.writeString(first.resolve("level.dat"), "local play in first installation")
        MinecraftSaves.install(repo, secondSaves, "World")
        assertEquals("version one", Files.readString(second.resolve("level.dat")))
        assertEquals(ManagedSaveState.CHANGED, MinecraftSaves.inspectManaged(repo, firstSaves).single().state)
        assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(repo, secondSaves).single().state)
        assertFailsWith<IOException> { MinecraftSaves.install(repo, firstSaves, "World") }
    }

    @Test
    fun `legacy install records migrate into the world repository without overwriting later play`() {
        val repo = repository()
        val saves = root.resolve("saves")
        val atSave = MinecraftSaves.install(repo, saves, "World").directory
        val marker = Files.walk(repo.workingDirectory.parent.resolve(".enderlink/minecraft-saves")).use { paths ->
            paths.filter { it.fileName.toString() == "World.properties" }.findFirst().orElseThrow()
        }
        val legacy = saves.resolve(".enderlink-sync/World.properties")
        Files.move(marker, legacy)
        assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(repo, saves).single().state)
        Files.writeString(atSave.resolve("level.dat"), "unpublished play")
        assertFailsWith<IOException> { MinecraftSaves.install(repo, saves, "World") }
        assertEquals("unpublished play", Files.readString(atSave.resolve("level.dat")))
        Files.writeString(atSave.resolve("level.dat"), "version one")
        MinecraftSaves.install(repo, saves, "World")
        assertTrue(Files.isRegularFile(marker))
        assertFalse(Files.exists(legacy))
    }

    @Test
    fun `a foreign legacy record cannot poison a fresh installation or authorize overwriting another world`() {
        val repo = repository()
        val saves = Files.createDirectory(root.resolve("saves"))
        val metadata = Files.createDirectory(saves.resolve(".enderlink-sync"))
        val legacy = Files.writeString(metadata.resolve("World.properties"), "worldId=another-world\nversionId=missing\n")
        val installed = MinecraftSaves.install(repo, saves, "World")
        assertEquals("version one", Files.readString(installed.directory.resolve("level.dat")))
        assertTrue(Files.exists(legacy), "Unrelated legacy records are not deleted")
        val other = Files.createDirectory(saves.resolve("Other"))
        Files.writeString(other.resolve("level.dat"), "another world")
        Files.writeString(metadata.resolve("Other.properties"), "worldId=another-world\nversionId=missing\n")
        assertFailsWith<IOException> { MinecraftSaves.install(repo, saves, "Other") }
        assertEquals("another world", Files.readString(other.resolve("level.dat")))
    }

    @Test
    fun `removed save can be reinstalled while retaining its old metadata and history`() {
        val repo = repository()
        val saves = root.resolve("saves")
        val installed = MinecraftSaves.install(repo, saves, "World")
        Files.move(installed.directory, root.resolve("manually-moved-world"))
        MinecraftSaves.install(repo, saves, "World")
        assertEquals("version one", Files.readString(installed.directory.resolve("level.dat")))
        assertEquals("version one", Files.readString(root.resolve("manually-moved-world/level.dat")))
    }

    @Test
    fun `open source world cannot be imported while lock is held`() {
        val source = Files.createDirectories(root.resolve("source"))
        Files.writeString(source.resolve("level.dat"), "world")
        val session = source.resolve("session.lock")
        Files.writeString(session, "session")
        FileChannel.open(session, WRITE).use { channel ->
            channel.lock().use { assertFailsWith<IOException> { MinecraftSaves.requireClosed(source) } }
        }
        MinecraftSaves.requireClosed(source)
    }

    private fun repository(): WorldRepository {
        val repo = WorldRepository(root.resolve("repository"))
        Files.createDirectories(repo.workingDirectory)
        Files.writeString(repo.workingDirectory.resolve("level.dat"), "version one")
        Files.writeString(repo.workingDirectory.resolve("unchanged.dat"), "same bytes")
        repo.publish(repo.workingDirectory)
        return repo
    }

    @Test
    fun `received world appears in saves and later version updates same folder`() {
        val repo = repository()
        val saves = root.resolve("minecraft/saves")
        val first = MinecraftSaves.install(repo, saves, "My World")
        assertEquals("version one", Files.readString(first.directory.resolve("level.dat")))
        assertEquals(repo.current()!!.versionId, first.versionId)
        assertTrue(Files.isRegularFile(first.directory.resolve("session.lock")))

        // Minecraft changes session.lock even when no blocks in the world have changed.
        Files.writeString(first.directory.resolve("session.lock"), "closed session")
        Files.writeString(repo.workingDirectory.resolve("level.dat"), "version two")
        repo.publish(repo.workingDirectory)
        val next = MinecraftSaves.install(repo, saves, "My World")
        assertEquals(first.directory, next.directory)
        assertEquals("version two", Files.readString(next.directory.resolve("level.dat")))
        assertEquals("same bytes", Files.readString(next.directory.resolve("unchanged.dat")))
        assertTrue(next.reusedFiles >= 1)
        assertFalse(Files.exists(saves.resolve(".enderlink-sync/My World.backup")))
        assertFalse(Files.exists(saves.resolve(".enderlink-sync/My World.pending")))
    }

    @Test
    fun `local changes and open game are never overwritten`() {
        val repo = repository()
        val saves = root.resolve("saves")
        val installed = MinecraftSaves.install(repo, saves, "World")
        Files.writeString(repo.workingDirectory.resolve("level.dat"), "incoming update")
        repo.publish(repo.workingDirectory)
        Files.writeString(installed.directory.resolve("level.dat"), "locally played world")
        assertFailsWith<IOException> { MinecraftSaves.install(repo, saves, "World") }
        assertEquals("locally played world", Files.readString(installed.directory.resolve("level.dat")))

        Files.writeString(installed.directory.resolve("level.dat"), "version one")
        FileChannel.open(installed.directory.resolve("session.lock"), WRITE).use { channel ->
            channel.lock().use {
                assertFailsWith<IOException> { MinecraftSaves.install(repo, saves, "World") }
            }
        }
        assertEquals("version one", Files.readString(installed.directory.resolve("level.dat")))
    }

    @Test
    fun `managed save inspection detects play without changing the save`() {
        val repo = repository()
        val saves = root.resolve("saves")
        val installed = MinecraftSaves.install(repo, saves, "World")
        assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(repo, saves).single().state)

        Files.writeString(installed.directory.resolve("session.lock"), "closed session")
        assertEquals(ManagedSaveState.UNCHANGED, MinecraftSaves.inspectManaged(repo, saves).single().state)
        Files.writeString(installed.directory.resolve("level.dat"), "played version")
        assertEquals(ManagedSaveState.CHANGED, MinecraftSaves.inspectManaged(repo, saves).single().state)
        assertEquals("played version", Files.readString(installed.directory.resolve("level.dat")))

        FileChannel.open(installed.directory.resolve("session.lock"), WRITE).use { channel ->
            channel.lock().use {
                assertEquals(ManagedSaveState.OPEN, MinecraftSaves.inspectManaged(repo, saves).single().state)
            }
        }
    }

    @Test
    fun `unrelated preexisting world is not replaced`() {
        val repo = repository()
        val saves = Files.createDirectory(root.resolve("saves"))
        val other = Files.createDirectory(saves.resolve("World"))
        Files.writeString(other.resolve("level.dat"), "somebody else's world")
        assertFailsWith<IOException> { MinecraftSaves.install(repo, saves, "World") }
        assertEquals("somebody else's world", Files.readString(other.resolve("level.dat")))
    }

    @Test
    fun `interrupted swap restores previous save before retry`() {
        val repo = repository()
        val saves = root.resolve("saves")
        val first = MinecraftSaves.install(repo, saves, "World")
        val backup = saves.resolve(".enderlink-sync/World.backup")
        Files.move(first.directory, backup)
        val recovered = MinecraftSaves.install(repo, saves, "World")
        assertEquals(first.directory, recovered.directory)
        assertEquals("version one", Files.readString(recovered.directory.resolve("level.dat")))
        assertFalse(Files.exists(backup))
    }

    @Test
    fun `installed legacy world gives the chosen owner their own player data`() {
        val ownerA = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        val ownerB = UUID.fromString("123e4567-e89b-12d3-a456-426614174001")
        val source = Files.createDirectory(root.resolve("source"))
        writeLegacyLevel(source.resolve("level.dat"), "minecraft:diamond")
        val players = Files.createDirectory(source.resolve("playerdata"))
        writePlayer(players.resolve("$ownerB.dat"), "minecraft:emerald")
        val repo = WorldRepository(root.resolve("repository"))
        repo.publishSingleplayer(source, ownerA)
        val saves = root.resolve("saves")
        val installed = MinecraftSaves.install(repo, saves, "World", owner = ownerB)
        assertTrue(String(PlayerDataInspector.extractLegacyPlayer(installed.directory), Charsets.ISO_8859_1)
            .contains("minecraft:emerald"))
        assertTrue(String(PlayerDataInspector.extractLegacyPlayer(repo.workingDirectory), Charsets.ISO_8859_1)
            .contains("minecraft:diamond"))
        assertTrue(Files.exists(installed.directory.resolve("playerdata/$ownerA.dat")))
        MinecraftSaves.install(repo, saves, "World", owner = ownerB)
        Files.move(installed.directory, saves.resolve(".enderlink-sync/World.backup"))
        MinecraftSaves.install(repo, saves, "World", owner = ownerB)
        writeLegacyLevel(installed.directory.resolve("level.dat"), "minecraft:gold_ingot")
        assertFailsWith<IOException> { MinecraftSaves.install(repo, saves, "World", owner = ownerB) }
    }

    private fun writeLegacyLevel(path: Path, item: String) {
        DataOutputStream(GZIPOutputStream(Files.newOutputStream(path))).use { output ->
            output.writeByte(10); output.writeUTF("")
            output.writeByte(10); output.writeUTF("Data")
            output.writeByte(10); output.writeUTF("Player")
            output.writeByte(8); output.writeUTF("Item"); output.writeUTF(item)
            output.writeByte(0); output.writeByte(0); output.writeByte(0)
        }
    }

    private fun writePlayer(path: Path, item: String) {
        DataOutputStream(GZIPOutputStream(Files.newOutputStream(path))).use { output ->
            output.writeByte(10); output.writeUTF("")
            output.writeByte(8); output.writeUTF("Item"); output.writeUTF(item)
            output.writeByte(0)
        }
    }
}
