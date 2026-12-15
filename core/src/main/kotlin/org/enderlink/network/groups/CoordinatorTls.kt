package org.enderlink.network.groups

import java.io.IOException
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** An explicit CA is trusted only by this client; normal TLS hostname checks stay enabled. */
object CoordinatorTls {
    fun client(caFile: String = ""): HttpClient {
        val builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        if (caFile.isNotBlank()) builder.sslContext(context(Path.of(caFile)))
        return builder.build()
    }

    private fun context(path: Path): SSLContext {
        val certificates = try {
            Files.newInputStream(path).use { input ->
                val data = input.readNBytes(64 * 1024 + 1)
                if (data.size > 64 * 1024) throw IOException("Файл CA превышает 64 КиБ")
                CertificateFactory.getInstance("X.509").generateCertificates(data.inputStream())
                    .map { it as X509Certificate }
            }
        } catch (error: IOException) { throw error }
        catch (error: Exception) { throw IOException("Не удалось прочитать сертификат CA", error) }
        if (certificates.isEmpty() || certificates.any { it.basicConstraints < 0 })
            throw IOException("Файл CA должен содержать PEM или DER сертификат центра сертификации")
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        certificates.forEachIndexed { index, certificate -> store.setCertificateEntry("ca-$index", certificate) }
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        managers.init(store)
        return SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, SecureRandom()) }
    }
}
