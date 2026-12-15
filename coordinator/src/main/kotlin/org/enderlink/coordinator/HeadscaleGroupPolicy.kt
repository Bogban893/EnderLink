package org.enderlink.coordinator

import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions

/** Headscale users must be enrolled as `el-<EnderLink ID>` for these rules to match. */
object HeadscaleGroupPolicy {
    // Headscale 0.29.8 treats an empty ACL list as unrestricted. This nonexistent
    // principal keeps the policy nonempty when no accepted group has two members.
    private const val DENY_SENTINEL = "{\"action\":\"accept\",\"src\":[\"el-policy-deny-sentinel@\"],\"dst\":[\"el-policy-deny-sentinel@:*\"]}"

    fun username(id: String): String = "el-${canonicalEnderLinkId(id)}"

    /** ACLs are additive; overlapping accepted groups preserve their other connections. */
    fun render(groups: Collection<GroupRecord>): String {
        val rules = groups.sortedBy(GroupRecord::id).mapNotNull { group ->
            if (group.ownerId !in group.members || group.members.intersect(group.invited).isNotEmpty())
                throw IOException("Некорректный состав группы ${group.id}")
            val users = group.members.map(::username).sorted()
            if (users.size < 2) null else {
                val src = users.joinToString(",") { "\"$it@\"" }
                val dst = users.joinToString(",") { "\"$it@:*\"" }
                "{\"action\":\"accept\",\"src\":[$src],\"dst\":[$dst]}"
            }
        }
        return "{\"acls\":[${(listOf(DENY_SENTINEL) + rules).joinToString(",")}]}\n"
    }

    /** Writes a complete policy on the same filesystem, never a partial active document. */
    fun write(path: Path, groups: Collection<GroupRecord>) {
        val content = render(groups).toByteArray(Charsets.UTF_8)
        val target = path.toAbsolutePath().normalize()
        val parent = target.parent
        Files.createDirectories(parent)
        val attrs = if (Files.getFileStore(parent).supportsFileAttributeView("posix"))
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--"))) else emptyArray()
        val pending = Files.createTempFile(parent, ".enderlink-policy-", ".tmp", *attrs)
        try {
            FileChannel.open(pending, WRITE).use { channel ->
                val data = java.nio.ByteBuffer.wrap(content)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            Files.move(pending, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(pending) }
    }
}
