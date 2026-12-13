package org.enderlink.coordinator

import com.google.gson.JsonParser
import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

fun interface EnrollmentProvider {
    /** Returns a single-use key. Never log the return value or include it in errors. */
    fun issueKey(enderLinkId: String): String
}

/** Local Headscale 0.29.8 CLI. Each permanent EnderLink ID maps to one Headscale user. */
class HeadscaleCliEnrollmentProvider(private val binary: String, private val config: Path) : EnrollmentProvider {
    @Synchronized override fun issueKey(enderLinkId: String): String {
        val name = HeadscaleGroupPolicy.username(canonicalEnderLinkId(enderLinkId))
        val listed = JsonParser.parseString(run("users", "list", "--name", name, "--output", "json"))
        val users = if (listed.isJsonNull) emptyList() else listed.asJsonArray.toList()
        if (users.size > 1) throw IOException("Несколько пользователей Headscale с одним ID")
        val userId = if (users.size == 1) {
            val user = users[0].asJsonObject
            if (user.get("name")?.asString != name) throw IOException("Headscale вернул другого пользователя")
            user.get("id")?.asString ?: throw IOException("Headscale не вернул ID пользователя")
        } else {
            val created = JsonParser.parseString(run("users", "create", name, "--output", "json")).asJsonObject
            if (created.get("name")?.asString != name) throw IOException("Headscale создал другого пользователя")
            created.get("id")?.asString ?: throw IOException("Headscale не вернул ID пользователя")
        }
        if (userId.toLongOrNull()?.let { it > 0 } != true) throw IOException("Некорректный ID пользователя Headscale")
        val response = JsonParser.parseString(run("preauthkeys", "create", "--user", userId,
            "--expiration", "10m", "--output", "json")).asJsonObject
        return response.get("key")?.asString?.takeIf { it.isNotBlank() }
            ?: throw IOException("Headscale не выдал ключ регистрации")
    }

    private fun run(vararg args: String): String {
        val attributes = if (Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir"))).supportsFileAttributeView("posix"))
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else emptyArray()
        val output = Files.createTempFile("enderlink-headscale-", ".json", *attributes)
        try {
            val process = ProcessBuilder(listOf(binary, "--config", config.toAbsolutePath().toString()) + args)
                .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                    environment().keys.removeIf { it.startsWith("HEADSCALE_") }
                }.start()
            try {
                if (!process.waitFor(7, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    throw IOException("Таймаут команды Headscale")
                }
            } catch (error: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw IOException("Команда Headscale прервана", error)
            }
            if (process.exitValue() != 0) throw IOException("Headscale отклонил команду ${args[0]} (код ${process.exitValue()})")
            val bytes = Files.newInputStream(output).use { it.readNBytes(65_537) }
            if (bytes.size > 65_536) throw IOException("Слишком большой ответ Headscale")
            return bytes.toString(Charsets.UTF_8)
        } catch (error: IOException) { throw error }
        catch (error: Exception) { throw IOException("Не удалось выполнить команду Headscale", error) }
        finally { Files.deleteIfExists(output) }
    }
}
