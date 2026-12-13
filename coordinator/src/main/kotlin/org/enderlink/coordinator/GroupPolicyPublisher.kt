package org.enderlink.coordinator

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

fun interface GroupPolicyPublisher {
    /** Returns only after Headscale has accepted the policy; clients update asynchronously. */
    fun publish(policy: String)
}

class GroupPolicyUnavailable(cause: Throwable) : IOException("Headscale не подтвердил обновление правил доступа", cause)

/** Local Headscale CLI against a server configured with `policy.mode: database`. */
class HeadscaleCliPolicyPublisher(private val binary: String, private val config: Path) : GroupPolicyPublisher {
    override fun publish(policy: String) {
        val attrs = if (Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir"))).supportsFileAttributeView("posix"))
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else emptyArray()
        val pending = Files.createTempFile("enderlink-acl-", ".hujson", *attrs)
        try {
            Files.writeString(pending, policy)
            val process = ProcessBuilder(binary, "--config", config.toAbsolutePath().toString(),
                "policy", "set", "--file", pending.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                    environment().keys.removeIf { it.startsWith("HEADSCALE_") }
                }.start()
            try {
                if (!process.waitFor(7, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    throw IOException("Таймаут обновления правил Headscale")
                }
            } catch (error: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw error
            }
            if (process.exitValue() != 0)
                throw IOException("Headscale отклонил правила доступа (код ${process.exitValue()})")
        } finally { Files.deleteIfExists(pending) }
    }
}
