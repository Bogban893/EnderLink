package org.enderlink.network.groups

import org.enderlink.network.iroh.IrohProfile
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration

/** Blocking client; the caller owns the locked profile and must keep the returned key private. */
class EnrollmentClient(private val baseUri: URI, private val http: HttpClient = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5)).build()) {
    private val transport = CoordinatorHttp(baseUri, http)

    fun requestKey(profile: IrohProfile): String {
        val nonce = transport.request("challenge", HttpRequest.BodyPublishers.noBody(), "GET", 32)
        if (nonce.size != 32) throw IOException("Координатор не выдал проверочный код")
        val payload = EnrollmentProtocol.encode(EnrollmentRequest(nonce, profile.id))
        val signed = EnrollmentProtocol.signed(payload, profile.signProof(payload))
        return EnrollmentProtocol.decodeKey(transport.request("enroll", HttpRequest.BodyPublishers.ofByteArray(signed),
            "POST", EnrollmentProtocol.MAX_RESPONSE))
    }
}
