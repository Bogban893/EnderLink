package org.enderlink.minecraft

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

data class LauncherPlayerProfile(val name: String, val uuid: UUID, val source: Path) {
    override fun toString(): String = "$name — $uuid (${source.fileName})"
}

data class LauncherProfileDiscovery(val profiles: List<LauncherPlayerProfile>, val unreadableFiles: List<Path>)

/**
 * Reads local player identities, without authenticating accounts or retaining their tokens.
 * Blocking filesystem access: call outside the UI thread. Files are never modified.
 */
object LauncherProfiles {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private val playerName = Regex("[A-Za-z0-9_]{1,16}")
    private val compactUuid = Regex("[0-9a-fA-F]{32}")
    private val fullUuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val filenames = listOf(
        "TlauncherProfiles.json", "TLauncherProfiles.json",
        "launcher_accounts.json", "launcher_accounts_microsoft_store.json",
        "launcher_profiles.json", "launcher_profiles_microsoft_store.json",
    )

    /** Scans only known launcher filenames directly inside the supplied game directories. */
    fun discover(gameDirectories: List<Path>): LauncherProfileDiscovery {
        val profiles = mutableListOf<LauncherPlayerProfile>()
        val unreadable = mutableListOf<Path>()
        for (directory in gameDirectories.map { it.toAbsolutePath().normalize() }.distinct()) {
            for (filename in filenames) {
                val file = directory.resolve(filename)
                if (!Files.exists(file, NOFOLLOW_LINKS)) continue
                try { profiles += read(file) }
                catch (_: IOException) { unreadable.add(file) }
            }
        }
        return LauncherProfileDiscovery(distinct(profiles), unreadable)
    }

    /**
     * Supports TLauncher accounts (including FREE), official launcher accounts and legacy
     * authenticationDatabase profiles. Account IDs, clientToken and selectedAccountUUID
     * are not player UUIDs. Missing player UUIDs are never guessed from a nickname.
     * Parse errors omit JSON contents and parser causes because those may contain tokens.
     */
    fun read(file: Path): List<LauncherPlayerProfile> {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw IOException("Не найден обычный файл профилей: $file")
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        if (bytes.size > MAX_BYTES) throw IOException("Слишком большой файл профилей: $file")
        val root = try {
            JsonReader(StringReader(bytes.toString(Charsets.UTF_8))).use { reader ->
                reader.strictness = Strictness.STRICT
                reader.nestingLimit = 64
                val parsed = JsonParser.parseReader(reader)
                if (!parsed.isJsonObject || reader.peek() != JsonToken.END_DOCUMENT) {
                    throw IOException("Некорректный JSON профилей: $file")
                }
                parsed.asJsonObject
            }
        } catch (_: JsonParseException) {
            throw IOException("Некорректный JSON профилей: $file")
        } catch (_: IOException) {
            throw IOException("Некорректный JSON профилей: $file")
        }
        val source = file.toAbsolutePath().normalize()
        val profiles = mutableListOf<LauncherPlayerProfile>()
        fun add(name: String?, id: String?) {
            if (name == null || !playerName.matches(name)) return
            val uuid = parseUuid(id) ?: return
            profiles += LauncherPlayerProfile(name, uuid, source)
        }
        for (account in root.obj("accounts")?.entrySet().orEmpty()) {
            val data = account.value.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: continue
            val minecraft = data.obj("minecraftProfile")
            if (minecraft != null) add(minecraft.string("name"), minecraft.string("id"))
            else add(data.string("displayName") ?: data.string("username"), data.string("uuid"))
        }
        for (account in root.obj("authenticationDatabase")?.entrySet().orEmpty()) {
            val data = account.value.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: continue
            for (profile in data.obj("profiles")?.entrySet().orEmpty()) {
                val dataProfile = profile.value.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: continue
                add(dataProfile.string("displayName"), profile.key)
            }
        }
        return distinct(profiles)
    }

    private fun parseUuid(value: String?): UUID? {
        val raw = value ?: return null
        val normalized = when {
            fullUuid.matches(raw) -> raw
            compactUuid.matches(raw) -> "${raw.take(8)}-${raw.substring(8, 12)}-${raw.substring(12, 16)}-${raw.substring(16, 20)}-${raw.substring(20)}"
            else -> return null
        }
        return UUID.fromString(normalized)
    }

    private fun distinct(profiles: List<LauncherPlayerProfile>): List<LauncherPlayerProfile> =
        profiles.distinctBy { it.name to it.uuid }.sortedWith(compareBy({ it.name.lowercase() }, { it.uuid.toString() }))

    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf(JsonElement::isJsonObject)?.asJsonObject
    private fun JsonObject.string(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString?.takeIf(String::isNotBlank)
}
