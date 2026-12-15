package org.enderlink.coordinator

import org.enderlink.network.groups.CoordinatorTls
import org.enderlink.network.groups.EnrollmentClient
import org.enderlink.network.groups.GroupClient
import org.enderlink.network.groups.NavigatorClient
import org.enderlink.network.groups.NavigatorConfiguration
import org.enderlink.network.iroh.IrohProfile
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.IOException
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Opt-in real Headscale 0.29.8 test; no public network or system adapter is involved. */
class HeadscaleCoordinatorIntegrationTest {
    @Test
    fun `signed groups publish policy and accepted members receive distinct enrollment keys`() {
        val binary = System.getenv("ENDERLINK_HEADSCALE_BINARY")?.let(Path::of)
        assumeTrue(binary != null && Files.isExecutable(binary), "Set ENDERLINK_HEADSCALE_BINARY for this test")
        val directory = Files.createTempDirectory("elcoord-")
        try {
            val cert = directory.resolve("cert.pem")
            val key = directory.resolve("key.pem")
            runCommand("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                "-subj", "/CN=EnderLink-local-test", "-addext", "subjectAltName=IP:127.0.0.1",
                "-addext", "basicConstraints=critical,CA:TRUE", "-keyout", key.toString(), "-out", cert.toString())
            val port = ServerSocket(0).use { it.localPort }
            val stunPort = DatagramSocket(0).use { it.localPort }
            val source = Files.readString(Path.of("../network-helper/server/config.example.yaml"))
            val config = directory.resolve("config.yaml")
            Files.writeString(config, source.replace("https://network.example.com", "https://127.0.0.1:$port")
                .replace("0.0.0.0:8443", "127.0.0.1:$port")
                .replace("0.0.0.0:3478", "127.0.0.1:$stunPort")
                .replace("127.0.0.1:9090", "127.0.0.1:0")
                .replace("127.0.0.1:50443", "127.0.0.1:0")
                .replace("/var/lib/headscale", directory.toString())
                .replace("/etc/headscale/certs/fullchain.pem", cert.toString())
                .replace("/etc/headscale/certs/privkey.pem", key.toString())
                .replace("mode: file", "mode: database"))
            val headscale = binary.toString()
            runCommand(headscale, "--config", config.toString(), "configtest")
            val process = ProcessBuilder(headscale, "--config", config.toString(), "serve")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                    environment().keys.removeIf { it.startsWith("HEADSCALE_") }
                }.start()
            try {
                CoordinatorTls.client(cert.toString()).use { http ->
                    val health = URI("https://127.0.0.1:$port/health")
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                    while (true) {
                        if (!process.isAlive) throw IOException("Headscale остановился при запуске")
                        val ready = runCatching { http.send(HttpRequest.newBuilder(health).GET().build(),
                            HttpResponse.BodyHandlers.discarding()).statusCode() == 200 }.getOrDefault(false)
                        if (ready) break
                        if (System.nanoTime() >= deadline) throw IOException("Headscale не стал готов за 15 секунд")
                        Thread.sleep(100)
                    }
                }
                val publisher = HeadscaleCliPolicyPublisher(headscale, config)
                val enrollment = HeadscaleCliEnrollmentProvider(headscale, config)
                val connection = NavigatorConfiguration("https://127.0.0.1:$port")
                CoordinatorService.open(groupsPath = directory.resolve("groups.dat"),
                    policyPublisher = publisher, enrollmentProvider = enrollment, configuration = connection).use { service ->
                    service.start()
                    val base = URI("http://127.0.0.1:${service.port}/")
                    CoordinatorTls.client().use { http -> assertEquals(connection, NavigatorClient(base, http).configuration()) }
                    IrohProfile.open(directory.resolve("A")).use { a ->
                        IrohProfile.open(directory.resolve("B")).use { b ->
                            IrohProfile.open(directory.resolve("C")).use { c ->
                                val groups = GroupClient(base)
                                val keys = EnrollmentClient(base)
                                val ab = groups.create(a, "AB", "network-password").groups.single().id
                                assertFailsWith<IOException> { keys.requestKey(b) }
                                assertFailsWith<IOException> { groups.join(b, ab, "wrong") }
                                groups.join(b, ab, "network-password")
                                val keyA = keys.requestKey(a)
                                val keyB = keys.requestKey(b)
                                assertTrue(keyA.isNotBlank() && keyB.isNotBlank() && keyA != keyB)
                                val bc = groups.create(b, "BC").groups.first { it.name == "BC" }.id
                                groups.invite(b, bc, c.id)
                                groups.accept(c, bc)
                                groups.revoke(a, ab, b.id)
                                assertFailsWith<IOException> { groups.join(b, ab, "network-password") }
                                assertEquals(setOf(c.id), groups.list(b).allowedPeers)
                                assertTrue(keys.requestKey(c).isNotBlank())
                                val policy = runCommand(headscale, "--config", config.toString(),
                                    "policy", "get", "--output", "json")
                                assertTrue(policy.contains("el-${b.id}@") && policy.contains("el-${c.id}@"))
                                assertTrue(!policy.contains("el-${a.id}@"))
                            }
                        }
                    }
                }
            } finally {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun runCommand(vararg command: String): String {
        val output = Files.createTempFile("elcoord-command-", ".out")
        try {
            val process = ProcessBuilder(*command).redirectOutput(output.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                    environment().keys.removeIf { it.startsWith("HEADSCALE_") }
                }.start()
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException("Таймаут команды ${command.first()}")
            }
            if (process.exitValue() != 0) throw IOException("Команда ${command.first()} завершилась с кодом ${process.exitValue()}")
            val bytes = Files.newInputStream(output).use { it.readNBytes(65_537) }
            if (bytes.size > 65_536) throw IOException("Слишком большой вывод ${command.first()}")
            return bytes.toString(Charsets.UTF_8)
        } finally { Files.deleteIfExists(output) }
    }
}
