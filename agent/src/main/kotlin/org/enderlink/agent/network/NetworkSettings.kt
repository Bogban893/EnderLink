package org.enderlink.agent.network

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import org.enderlink.network.groups.NavigatorConfiguration
import org.enderlink.network.groups.NavigatorProtocol

data class NetworkSettings(
    val useDefaultServer: Boolean = true,
    val customServer: String = "",
    val helperExecutable: String = "",
    val autoConnect: Boolean = false,
    val hostname: String = "",
    val authKeyFile: String = "",
    val tlsCaFile: String = "",
    val ipv4Prefix: String = "100.120.0.0/24",
    val stateDirectory: String = "",
    val selectedServer: String = "",
    val defaultServer: String = "",
    val coordinatorUrl: String = "",
)

/** Deployment supplies the public endpoint; no fictitious server or public Tailscale fallback. */
object NetworkDefaults {
    fun directory(): Path = System.getProperty("enderlink.network.agent.state")?.let(Path::of)
        ?: Path.of(System.getProperty("user.home"), ".enderlink", "network-agent")
    private val packagedProperties: Properties by lazy { Properties().apply {
        NetworkDefaults::class.java.getResourceAsStream("/enderlink-network.properties")?.use(::load)
    } }
    fun server(): String {
        return (System.getProperty("enderlink.network.server") ?: packagedProperties.getProperty("server", ""))
            .trim().takeIf(String::isNotEmpty)?.let(::normalizeNetworkServer).orEmpty()
    }
    fun coordinator(): String = (System.getProperty("enderlink.network.coordinator")
        ?: packagedProperties.getProperty("coordinator", ""))
        .trim().takeIf(String::isNotEmpty)?.let(::normalizeCoordinatorUrl).orEmpty()
}

fun normalizeNetworkServer(input: String): String {
    val value = input.trim()
    if (value.isBlank() || value.length > 2048) throw IOException("Укажите IP или домен сервера сети")
    val uri = try { URI(if (value.contains("://")) value else "https://$value") }
        catch (_: Exception) { throw IOException("Некорректный адрес сервера сети") }
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null ||
        uri.rawFragment != null || uri.rawPath !in listOf("", "/") || (uri.port != -1 && uri.port !in 1..65535)) {
        throw IOException("Укажите HTTPS-сервер: IP или домен и необязательный порт, без пути и пароля")
    }
    return URI("https", null, uri.host.lowercase(), if (uri.port == 443) -1 else uri.port, null, null, null).toASCIIString()
}

fun normalizeCoordinatorUrl(input: String): String {
    val value = input.trim()
    if (value.startsWith("http://")) {
        val uri = try { URI(value) } catch (_: Exception) { throw IOException("Некорректный адрес координатора") }
        if (uri.host !in setOf("localhost", "127.0.0.1", "::1") || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in listOf("", "/") ||
            (uri.port != -1 && uri.port !in 1..65535)) throw IOException("Координатору нужен HTTPS")
        return URI("http", null, uri.host, uri.port, null, null, null).toASCIIString()
    }
    return normalizeNetworkServer(value)
}

internal class NetworkSettingsStore(private val directory: Path, private val defaultServer: String = NetworkDefaults.server()) {
    private val file = directory.resolve("settings.json")
    private var data = if (Files.exists(file)) readPrivateJson(file, 256 * 1024) else com.google.gson.JsonObject()
    private var persisted = data.deepCopy()

    fun current(): NetworkSettings {
        val useDefault = data.bool("useDefaultServer", true)
        val custom = data.string("customServer")
        val server = if (useDefault) defaultServer else normalizeNetworkServer(custom)
        val profile = data.getAsJsonObject("profiles")?.getAsJsonObject(serverId(server)) ?: com.google.gson.JsonObject()
        val packagedServerReady = useDefault && defaultServer.isNotBlank() && NetworkDefaults.coordinator().isNotBlank()
        return NetworkSettings(useDefault, custom, data.string("helperExecutable"), data.bool("autoConnect", packagedServerReady),
            profile.string("hostname", "enderlink-" + UUID.nameUUIDFromBytes(directory.toString().toByteArray()).toString().take(8)),
            profile.string("authKeyFile"), profile.string("tlsCaFile"), profile.string("ipv4Prefix", "100.120.0.0/24"),
            profile.string("stateDirectory", directory.resolve("servers").resolve(serverId(server)).resolve("state").toString()),
            server, defaultServer, profile.string("coordinatorUrl").ifBlank {
                if (useDefault) NetworkDefaults.coordinator() else ""
            })
    }

    fun select(useDefault: Boolean, address: String): NetworkSettings {
        val custom = if (useDefault) data.string("customServer") else normalizeNetworkServer(address)
        data.addProperty("useDefaultServer", useDefault)
        data.addProperty("customServer", custom)
        persist()
        return current()
    }

    /** Commit discovery and server selection together; existing VPN registrations remain keyed by control URL. */
    fun selectNavigator(address: String, config: NavigatorConfiguration, caFile: String): NetworkSettings {
        NavigatorProtocol.encode(config)
        val navigator = normalizeCoordinatorUrl(address)
        val server = normalizeNetworkServer(config.controlUrl)
        val before = data.deepCopy()
        try {
            data.addProperty("useDefaultServer", server == defaultServer && navigator == NetworkDefaults.coordinator())
            data.addProperty("customServer", server)
            val selected = current()
            return configure(selected.copy(coordinatorUrl = navigator, tlsCaFile = caFile, ipv4Prefix = config.ipv4Prefix))
        } catch (error: Exception) { data = before; throw error }
    }

    fun configure(settings: NetworkSettings): NetworkSettings {
        val current = current()
        if (settings.selectedServer != current.selectedServer) throw IOException("Сервер изменился; обновите настройки перед сохранением")
        if (!Regex("[a-zA-Z0-9][a-zA-Z0-9-]{0,62}").matches(settings.hostname)) throw IOException("Имя компьютера: 1–63 латинских буквы, цифры и дефис")
        if (!NavigatorProtocol.validPrefix(settings.ipv4Prefix))
            throw IOException("Укажите подсеть /16–/30 внутри 100.64.0.0/10, совпадающую с Headscale")
        val coordinatorUrl = settings.coordinatorUrl.takeIf(String::isNotBlank)?.let(::normalizeCoordinatorUrl).orEmpty()
        for (path in listOf(settings.helperExecutable, settings.authKeyFile, settings.tlsCaFile)) {
            if (path.isNotBlank() && (!Path.of(path).isAbsolute || !Files.isRegularFile(Path.of(path)))) throw IOException("Выберите существующий файл: $path")
        }
        val profiles = data.getAsJsonObject("profiles") ?: com.google.gson.JsonObject().also { data.add("profiles", it) }
        if (profiles.size() >= 128 && !profiles.has(serverId(current.selectedServer))) throw IOException("Слишком много сохранённых серверов")
        profiles.add(serverId(current.selectedServer), networkJson.toJsonTree(settings.copy(
            stateDirectory = current.stateDirectory, coordinatorUrl = coordinatorUrl)))
        data.addProperty("helperExecutable", settings.helperExecutable)
        data.addProperty("autoConnect", settings.autoConnect)
        persist()
        return current()
    }

    fun importConfig(path: Path): NetworkSettings {
        val source = readPrivateJson(path)
        val server = normalizeNetworkServer(source.string("control_url"))
        fun resolve(field: String): String = source.string(field).takeIf(String::isNotBlank)?.let {
            path.parent.resolve(it).normalize().toAbsolutePath().toString()
        }.orEmpty()
        val state = resolve("state_directory").ifBlank { throw IOException("Для сохранения регистрации укажите state_directory в импортируемом config.json") }
        val profiles = data.getAsJsonObject("profiles")
        if (profiles != null && profiles.size() >= 128 && !profiles.has(serverId(server))) throw IOException("Слишком много сохранённых серверов")
        profiles?.entrySet()?.forEach { (id, value) ->
            if (id != serverId(server) && value.asJsonObject.string("stateDirectory") == state)
                throw IOException("Этот каталог регистрации уже используется другим сервером")
        }
        val before = data.deepCopy()
        try {
            data.addProperty("useDefaultServer", false)
            data.addProperty("customServer", server)
            val profile = profiles ?: com.google.gson.JsonObject().also { data.add("profiles", it) }
            profile.add(serverId(server), com.google.gson.JsonObject().apply { addProperty("stateDirectory", state) })
            val current = current()
            val ca = resolve("tls_ca_file").ifBlank {
                path.parent.resolve("lan-ca.cer").takeIf(Files::isRegularFile)?.toString().orEmpty()
            }
            return configure(current.copy(hostname = source.string("hostname", current.hostname),
                authKeyFile = resolve("auth_key_file"), tlsCaFile = ca, ipv4Prefix = source.string("ipv4_prefix", current.ipv4Prefix)))
        } catch (e: Exception) { data = before; throw e }
    }

    private fun persist() {
        try {
            if (data.toString().toByteArray().size > 256 * 1024) throw IOException("Настройки сети превышают предел 256 КиБ")
            writePrivateJson(file, data); persisted = data.deepCopy()
        }
        catch (e: Exception) { data = persisted.deepCopy(); throw e }
    }
    private fun serverId(server: String) = MessageDigest.getInstance("SHA-256").digest(server.toByteArray()).joinToString("") { "%02x".format(it) }

}
