package org.enderlink.network.groups

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Shared bounded transport for the group's signed coordinator APIs. */
internal class CoordinatorHttp(private val baseUri: URI, private val http: HttpClient) {
    init {
        require(baseUri.scheme == "https" || baseUri.scheme == "http" &&
            baseUri.host in setOf("localhost", "127.0.0.1", "::1")) { "Координатору нужен HTTPS" }
        require(baseUri.userInfo == null && baseUri.query == null && baseUri.fragment == null &&
            (baseUri.path.isNullOrEmpty() || baseUri.path == "/")) { "Некорректный адрес координатора" }
    }

    fun request(path: String, body: HttpRequest.BodyPublisher, method: String, limit: Int): ByteArray = try {
        val message = HttpRequest.newBuilder(baseUri.resolve(path)).timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/octet-stream").method(method, body).build()
        val response = http.send(message, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { input ->
            val bytes = input.readNBytes(limit + 1)
            if (bytes.size > limit) throw IOException("Слишком большой ответ координатора")
            if (response.statusCode() != 200) throw IOException("Координатор ответил ${response.statusCode()}: " +
                bytes.toString(Charsets.UTF_8).take(200))
            bytes
        }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Обращение к координатору прервано", e)
    }
}
