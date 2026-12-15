package org.enderlink.agent.network

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet

internal val networkJson = Gson()

internal fun jsonObject(text: String): JsonObject = try {
    JsonReader(StringReader(text)).use { reader ->
        reader.strictness = Strictness.STRICT
        val value = JsonParser.parseReader(reader)
        if (!value.isJsonObject || reader.peek() != JsonToken.END_DOCUMENT) throw IOException("Invalid JSON object")
        value.asJsonObject
    }
} catch (e: IOException) { throw e } catch (_: RuntimeException) { throw IOException("Invalid JSON object") }

internal fun JsonObject.string(key: String, default: String = ""): String {
    val value = get(key) ?: return default
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) throw IOException("Invalid field: $key")
    return value.asString.also { if (it.length > 4096 || it.any { c -> c == '\u0000' || c == '\n' || c == '\r' }) throw IOException("Invalid field: $key") }
}
internal fun JsonObject.bool(key: String, default: Boolean = false): Boolean {
    val value = get(key) ?: return default
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isBoolean) throw IOException("Invalid field: $key")
    return value.asBoolean
}
internal fun JsonObject.number(key: String, default: Long = 0): Long = try {
    get(key)?.let { if (!it.isJsonPrimitive || !it.asJsonPrimitive.isNumber) throw IOException("Invalid field: $key"); it.asString.toLong() } ?: default
} catch (_: NumberFormatException) { throw IOException("Invalid field: $key") }

internal fun readPrivateJson(path: Path, limit: Int = 65536): JsonObject {
    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("Missing regular file: ${path.fileName}")
    val bytes = Files.newInputStream(path).use { it.readNBytes(limit + 1) }
    if (bytes.size > limit) throw IOException("File exceeds size limit: ${path.fileName}")
    return jsonObject(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
}

internal fun privateDirectory(path: Path): Path {
    Files.createDirectories(path)
    if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw IOException("Agent directory must not be a symbolic link")
    restrictAccess(path)
    return path
}

internal fun restrictAccess(path: Path) {
    val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
    if (posix != null) {
        posix.setPermissions(PosixFilePermissions.fromString(if (Files.isDirectory(path)) "rwx------" else "rw-------"))
        return
    }
    val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java, NOFOLLOW_LINKS)
        ?: throw IOException("Owner-only access is not supported on this filesystem")
    val entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.owner)
        .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
    if (Files.isDirectory(path)) entry.setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT)
    acl.acl = listOf(entry.build())
}

internal fun writePrivateJson(path: Path, value: Any) {
    val temporary = Files.createTempFile(path.parent, ".network-", ".tmp")
    try {
        restrictAccess(temporary)
        Files.writeString(temporary, networkJson.toJson(value))
        Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally { Files.deleteIfExists(temporary) }
}

/** Atomic owner-only write for a short-lived enrollment key; never include contents in errors. */
internal fun writePrivateText(path: Path, value: String): Path {
    val temporary = Files.createTempFile(path.parent, ".network-key-", ".tmp")
    try {
        restrictAccess(temporary)
        Files.writeString(temporary, value)
        Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        return path
    } finally { Files.deleteIfExists(temporary) }
}
