package org.enderlink.network.groups

import java.io.IOException
import java.nio.file.Files
import java.security.cert.CertificateFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class CoordinatorTlsTest {
    @Test
    fun `explicit CA accepts PEM and DER and rejects invalid or oversized input`() {
        val directory = Files.createTempDirectory("enderlink-ca-")
        try {
            val pem = directory.resolve("ca.pem")
            Files.writeString(pem, CERTIFICATE)
            CoordinatorTls.client(pem.toString()).use { assertNotNull(it.sslContext()) }
            val der = directory.resolve("ca.der")
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(CERTIFICATE.byteInputStream())
            Files.write(der, certificate.encoded)
            CoordinatorTls.client(der.toString()).use { assertNotNull(it.sslContext()) }
            Files.writeString(pem, "invalid")
            assertFailsWith<IOException> { CoordinatorTls.client(pem.toString()) }
            Files.write(pem, ByteArray(64 * 1024 + 1))
            assertFailsWith<IOException> { CoordinatorTls.client(pem.toString()) }
        } finally {
            Files.list(directory).use { paths -> paths.forEach(Files::deleteIfExists) }
            Files.deleteIfExists(directory)
        }
    }

    private companion object {
        // Public test CA only. The private key is not part of the repository.
        const val CERTIFICATE = """-----BEGIN CERTIFICATE-----
MIIDGTCCAgGgAwIBAgIUGZVb+YAF+4O+arQJI4hLOey0lqowDQYJKoZIhvcNAQEL
BQAwHDEaMBgGA1UEAwwRRW5kZXJMaW5rLXRlc3QtQ0EwHhcNMjYxMjA3MjIxNTU4
WhcNMzYxMjA0MjIxNTU4WjAcMRowGAYDVQQDDBFFbmRlckxpbmstdGVzdC1DQTCC
ASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBALvwiJ3dbCt5bcBXPip4Hr5G
z1K4hjPkGApth+cS5rR60Zr1DtUDnK5Kht4yrbYouTvH7Ar66BVuIRca2J58Uig6
tS9esbt+AH954132+hIedtziiJZrqDhJv9nBxlJemWsvCF5pItdvZAm7w9PRa/0S
vVZWdkVdRefwAokiab3mSybjzhSGgAZ05u1zuMfuDIbfjALK4rItnWtp723YL9Ox
IVsnPDYPXAswhG11kNX8zir1MHsKCV48RAOJbsoF9UjUge+nBLt/YSG4kgMNMNLN
EM+P9kaKjOofNRYxsnsZvB1KnAL20kNVRD5RPEAsJuYS7/s3NEZff4MucTgNOKcC
AwEAAaNTMFEwHQYDVR0OBBYEFN7loX3kzNMpSob+gmOQs/E6JC5oMB8GA1UdIwQY
MBaAFN7loX3kzNMpSob+gmOQs/E6JC5oMA8GA1UdEwEB/wQFMAMBAf8wDQYJKoZI
hvcNAQELBQADggEBABSMQALp13q2NQi4qJFMQyels6wdoOYx8TENeZ0gZA39/Yx2
1KjYNAzczibbFgwQZ1OiV7TDBV57YeI85KClLrMPctob4YY9hRafPzO6sOl6cptE
uHA3NgLNMsRYJJVMNJewLO3bFdWLlSf8mVJpLwGAwzqv9+cIsNZr/qzp1UryjAvI
YjLbNC4uOAcC7KPnoFlIvd9nvWJUUK9OhueXWXPw+tSFEBDiebswpFhLEJ3g0zaX
WghfcCPMCierRXAInKVkOHgKT2CNAKQrXZySHs02oU+pb+ykvdOZqLk0Ic5q+1xC
33Bqj7d5TVuxRrOOR42TpCzHMA5TgckdqYktQiQ=
-----END CERTIFICATE-----"""
    }
}
