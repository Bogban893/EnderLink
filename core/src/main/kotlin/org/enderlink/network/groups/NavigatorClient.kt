package org.enderlink.network.groups

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest

data class NavigatorConfiguration(val controlUrl: String, val ipv4Prefix: String = "100.120.0.0/24")

/** ELNC v1: public connection parameters from the HTTPS navigator selected by the user. */
object NavigatorProtocol {
    const val MAX_RESPONSE = 4096

    fun encode(config: NavigatorConfiguration): ByteArray {
        validate(config)
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(0x454c4e43); out.writeByte(1)
            out.writeUTF(config.controlUrl); out.writeUTF(config.ipv4Prefix)
        } }.toByteArray()
    }

    fun decode(bytes: ByteArray): NavigatorConfiguration {
        if (bytes.size > MAX_RESPONSE) throw IOException("Слишком большой ответ навигатора")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != 0x454c4e43 || input.readUnsignedByte() != 1)
                throw IOException("Неподдерживаемая версия навигатора; обновите сервер и клиент")
            NavigatorConfiguration(input.readUTF(), input.readUTF()).also { config ->
                if (input.available() != 0) throw IOException("Лишние данные в ответе навигатора")
                validate(config)
            }
        }
    }

    private fun validate(config: NavigatorConfiguration) {
        val uri = try { URI(config.controlUrl) } catch (error: Exception) { throw IOException("Некорректный адрес сети", error) }
        if (config.controlUrl.length > 2048 || uri.scheme != "https" || uri.host.isNullOrBlank() ||
            uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawPath !in listOf("", "/") || uri.port != -1 && uri.port !in 1..65535)
            throw IOException("Навигатор должен сообщить HTTPS-адрес сервера сети без пути и пароля")
        if (!validPrefix(config.ipv4Prefix)) throw IOException("Навигатор сообщил неподдерживаемую подсеть")
    }

    fun validPrefix(prefix: String): Boolean {
        val parts = prefix.split('/')
        if (parts.size != 2) return false
        val bits = parts[1].toIntOrNull()?.takeIf { it in 16..30 } ?: return false
        val octets = parts[0].split('.').map { part ->
            part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false
        }
        if (octets.size != 4 || octets[0] != 100 || octets[1] !in 64..127) return false
        val ip = octets.fold(0L) { acc, octet -> (acc shl 8) or octet.toLong() }
        return ip and ((1L shl (32 - bits)) - 1) == 0L
    }
}

/** Blocking bounded request; the supplied HTTP client retains normal TLS and hostname validation. */
class NavigatorClient(private val baseUri: URI, private val http: HttpClient) {
    fun configuration(): NavigatorConfiguration = NavigatorProtocol.decode(
        CoordinatorHttp(baseUri, http).request("network-config", HttpRequest.BodyPublishers.noBody(), "GET", NavigatorProtocol.MAX_RESPONSE))
}
