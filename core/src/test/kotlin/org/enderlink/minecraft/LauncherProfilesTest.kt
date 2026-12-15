package org.enderlink.minecraft

import org.enderlink.world.PlayerDataInspector
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LauncherProfilesTest {
    @TempDir lateinit var root: Path
    private val first = UUID.fromString("123e4567-e89b-42d3-a456-426614174000")
    private val second = UUID.fromString("123e4567-e89b-42d3-a456-426614174001")

    @Test
    fun `TLauncher includes local FREE profiles and keeps their saved UUID instead of guessing from nickname`() {
        val file = write("TlauncherProfiles.json", """
            {"clientToken":"not-a-player", "selectedAccountUUID":"account-id", "accounts":{
              "account-id":{"displayName":"LocalPlayer","username":"LocalPlayer","type":"FREE",
                "uuid":"${compact(first)}"},
              "another-account":{"displayName":"Registered","username":"account@example.com","type":"TLAUNCHER",
                "uuid":"$second","accessToken":"private-token","password":"private-password"}
            }}
        """)
        val original = Files.readAllBytes(file)
        val profiles = LauncherProfiles.read(file)
        assertEquals(listOf("LocalPlayer", "Registered"), profiles.map { it.name })
        assertEquals(listOf(first, second), profiles.map { it.uuid })
        assertTrue(first != PlayerDataInspector.offlineUuid("LocalPlayer"))
        assertEquals(file.toAbsolutePath(), profiles.first().source)
        assertFalse(profiles.toString().contains("private-"))
        assertFalse(profiles.toString().contains("account@example.com"))
        assertContentEquals(original, Files.readAllBytes(file))
    }

    @Test
    fun `official launcher uses Minecraft profile ID rather than account ID`() {
        val file = write("launcher_accounts.json", """
            {"accounts":{"$second":{"username":"mail@example.com", "localId":"$second",
              "accessToken":"private-token", "minecraftProfile":{"id":"${compact(first).uppercase()}","name":"Steve"}}}}
        """)
        val profile = LauncherProfiles.read(file).single()
        assertEquals("Steve", profile.name)
        assertEquals(first, profile.uuid)
    }

    @Test
    fun `legacy official launcher reads all player profiles and ignores game installations`() {
        val file = write("launcher_profiles.json", """
            {"profiles":{"$second":{"name":"Release 26.3","uuid":"$second"}},
             "authenticationDatabase":{"account-id":{"profiles":{
               "${compact(first)}":{"displayName":"Alex"}, "$second":{"displayName":"Steve"}
             }}}}
        """)
        assertEquals(listOf(first, second), LauncherProfiles.read(file).map { it.uuid })
    }

    @Test
    fun `invalid or missing UUIDs and user IDs are never silently turned into a player identity`() {
        val file = write("TlauncherProfiles.json", """
            {"clientToken":"$first", "accounts":{
              "$first":{"username":"MissingUuid","type":"FREE"},
              "short":{"displayName":"Short","uuid":"1-2-3-4-5"},
              "wrong-type":{"displayName":"Number","uuid":123},
              "bad":{"displayName":"Broken","uuid":"invalid"},
              "email":{"username":"mail@example.com","uuid":"$second"},
              "empty":null,
              "valid":{"username":"LocalPlayer","uuid":"$first","type":"FREE"}
            }}
        """)
        assertEquals(listOf("LocalPlayer"), LauncherProfiles.read(file).map { it.name })
        assertEquals(first, LauncherProfiles.read(file).single().uuid)
    }

    @Test
    fun `discovery merges duplicates but keeps different UUIDs for the same name and reports damaged files`() {
        val game = Files.createDirectory(root.resolve("игра с пробелами"))
        val other = Files.createDirectory(root.resolve("other"))
        val json = """{"accounts":{"account":{"displayName":"Player","uuid":"$first"}}}"""
        Files.writeString(game.resolve("TlauncherProfiles.json"), json)
        Files.writeString(game.resolve("launcher_accounts.json"), json)
        Files.writeString(other.resolve("TlauncherProfiles.json"), json.replace(first.toString(), second.toString()))
        val broken = Files.writeString(other.resolve("launcher_accounts.json"), "broken")
        Files.writeString(other.resolve("unrelated.json"), json)
        val found = LauncherProfiles.discover(listOf(game, other, game, root.resolve("missing")))
        assertEquals(listOf(first, second), found.profiles.map { it.uuid })
        assertEquals(listOf(broken), found.unreadableFiles)
        assertTrue(found.profiles.all { it.name == "Player" })
    }

    @Test
    fun `damaged JSON trailing content and excessive nesting do not expose credentials through exceptions`() {
        for ((index, json) in listOf(
            """{"accessToken":"private-token", "accounts":private-password}""",
            """{"accounts":{}} private-token""",
            "[".repeat(70) + "\"private-token\"" + "]".repeat(70),
        ).withIndex()) {
            val error = assertFailsWith<IOException> { LauncherProfiles.read(write("bad-$index.json", json)) }
            assertFalse(error.toString().contains("private-"))
            assertNull(error.cause)
        }
    }

    @Test
    fun `oversized files are rejected and an empty launcher is valid`() {
        val oversized = root.resolve("oversized.json")
        Files.write(oversized, ByteArray(4 * 1024 * 1024 + 1) { 32 })
        assertFailsWith<IOException> { LauncherProfiles.read(oversized) }
        assertTrue(LauncherProfiles.read(write("empty.json", """{"accounts":{}}""")).isEmpty())
    }

    private fun write(name: String, json: String): Path = Files.writeString(root.resolve(name), json.trimIndent())
    private fun compact(uuid: UUID): String = uuid.toString().replace("-", "")
}
