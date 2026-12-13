package org.enderlink.coordinator

import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID

/** Durable membership used for policy publication and enrollment authorization. */
data class GroupRecord(
    val id: String,
    val name: String,
    val ownerId: String,
    val members: Set<String>,
    val invited: Set<String>,
)

/** Serializes changes and commits a complete checksum-protected ELG1 snapshot atomically. */
class GroupDirectory(path: Path, private val policyPublisher: GroupPolicyPublisher? = null) : Closeable {
    private val file = path.toAbsolutePath().normalize()
    private val lockChannel: FileChannel
    private val lock: FileLock
    private var groups: Map<String, GroupRecord>
    private var publishedPolicy: String? = null
    private var closed = false

    init {
        val parent = file.parent
        Files.createDirectories(parent)
        lockChannel = FileChannel.open(parent.resolve("groups.lock"), CREATE, WRITE)
        lock = try { lockChannel.tryLock() ?: throw IOException("Каталог групп уже открыт другим процессом") }
            catch (e: OverlappingFileLockException) { lockChannel.close(); throw IOException("Каталог групп уже открыт", e) }
            catch (e: Exception) { lockChannel.close(); throw e }
        groups = try {
            read().also { loaded ->
                if (policyPublisher != null) publish(HeadscaleGroupPolicy.render(loaded.values))
            }
        } catch (e: Exception) { lock.release(); lockChannel.close(); throw e }
    }

    @Synchronized fun create(ownerId: String, name: String): GroupRecord {
        requireOpen()
        val owner = validId(ownerId)
        val title = validName(name)
        if (groups.size >= MAX_GROUPS || groupsFor(owner).size >= MAX_GROUPS_PER_ID)
            throw IOException("Достигнут предел числа групп")
        val group = GroupRecord(UUID.randomUUID().toString(), title, owner, setOf(owner), emptySet())
        change { it[group.id] = group }
        return group
    }

    @Synchronized fun invite(actorId: String, groupId: String, targetId: String): GroupRecord {
        val target = validId(targetId)
        val group = owned(actorId, groupId)
        if (target in group.members || target in group.invited) return group
        if (group.members.size + group.invited.size >= MAX_GROUP_SIZE || groupsFor(target).size >= MAX_GROUPS_PER_ID)
            throw IOException("Достигнут предел участников или приглашений")
        return replace(group.copy(invited = group.invited + target))
    }

    @Synchronized fun accept(actorId: String, groupId: String): GroupRecord {
        val actor = validId(actorId)
        val group = existing(groupId)
        if (actor in group.members) return group
        if (actor !in group.invited) throw IOException("Приглашение не найдено")
        return replace(group.copy(members = group.members + actor, invited = group.invited - actor))
    }

    /** A member leaves, or an invitee declines. The owner deletes the group instead. */
    @Synchronized fun leave(actorId: String, groupId: String) {
        val actor = validId(actorId)
        val group = existing(groupId)
        if (actor == group.ownerId) throw IOException("Создатель удаляет группу целиком")
        if (actor !in group.members && actor !in group.invited) throw IOException("Участник не найден")
        replace(group.copy(members = group.members - actor, invited = group.invited - actor), removesAccess = true)
    }

    @Synchronized fun revoke(actorId: String, groupId: String, targetId: String) {
        val group = owned(actorId, groupId)
        val target = validId(targetId)
        if (target == group.ownerId) throw IOException("Нельзя исключить создателя")
        if (target !in group.members && target !in group.invited) throw IOException("Участник не найден")
        replace(group.copy(members = group.members - target, invited = group.invited - target), removesAccess = true)
    }

    @Synchronized fun delete(actorId: String, groupId: String) {
        owned(actorId, groupId)
        change(removesAccess = true) { it.remove(groupId) }
    }

    @Synchronized fun groupsFor(id: String): List<GroupRecord> {
        requireOpen()
        val actor = validId(id)
        return groups.values.filter { actor in it.members || actor in it.invited }.sortedBy(GroupRecord::id)
    }

    /** A complete immutable view for deriving server-side network policy. */
    @Synchronized fun snapshot(): List<GroupRecord> {
        requireOpen()
        return groups.values.sortedBy(GroupRecord::id)
    }

    /** Authorization is a union: leaving one group keeps a connection allowed by another shared group. */
    @Synchronized fun allowedPeers(id: String): Set<String> {
        requireOpen()
        val actor = validId(id)
        return groups.values.asSequence().filter { actor in it.members }
            .flatMap { it.members.asSequence() }.filter { it != actor }.toSet()
    }

    private fun existing(id: String): GroupRecord { requireOpen(); return groups[id] ?: throw IOException("Группа не найдена") }
    private fun owned(actorId: String, groupId: String): GroupRecord = existing(groupId).also {
        if (it.ownerId != validId(actorId)) throw IOException("Составом управляет только создатель группы")
    }
    @Synchronized fun ensurePolicyPublished() {
        requireOpen()
        if (policyPublisher == null) return
        val current = HeadscaleGroupPolicy.render(groups.values)
        if (current != publishedPolicy) publish(current)
    }

    private fun replace(group: GroupRecord, removesAccess: Boolean = false): GroupRecord {
        change(removesAccess) { it[group.id] = group }
        return group
    }
    private fun change(removesAccess: Boolean = false, action: (MutableMap<String, GroupRecord>) -> Unit) {
        requireOpen()
        if (!removesAccess) ensurePolicyPublished()
        val updated = groups.toMutableMap()
        action(updated)
        val oldPolicy = if (policyPublisher != null) HeadscaleGroupPolicy.render(groups.values) else null
        val newPolicy = if (policyPublisher != null) HeadscaleGroupPolicy.render(updated.values) else null
        val policyChanged = oldPolicy != newPolicy
        // A revocation must reach Headscale before the durable group state acknowledges it.
        if (removesAccess && policyChanged) publish(newPolicy!!)
        try { write(updated) } catch (error: Exception) {
            if (removesAccess && policyChanged) {
                try { publish(oldPolicy!!) } catch (rollback: Exception) { error.addSuppressed(rollback) }
            }
            throw error
        }
        groups = updated
        // A grant becomes active only after its membership has been committed.
        if (!removesAccess && policyChanged) publish(newPolicy!!)
    }

    private fun publish(policy: String) {
        try { policyPublisher?.publish(policy); publishedPolicy = policy }
        catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw GroupPolicyUnavailable(error)
        }
        catch (error: Exception) { throw GroupPolicyUnavailable(error) }
    }

    private fun read(): Map<String, GroupRecord> {
        if (!Files.exists(file)) return emptyMap()
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw IOException("Ожидается обычный файл групп")
        val bytes = Files.newInputStream(file).use { it.readNBytes(MAX_BYTES + 1) }
        if (bytes.size > MAX_BYTES || bytes.size < 40) throw IOException("Повреждён файл групп")
        val payload = bytes.copyOfRange(0, bytes.size - 32)
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        if (!MessageDigest.isEqual(digest, bytes.copyOfRange(bytes.size - 32, bytes.size)))
            throw IOException("Контрольная сумма файла групп не совпадает")
        return DataInputStream(ByteArrayInputStream(payload)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Неподдерживаемый формат групп")
            val count = input.readInt()
            if (count !in 0..MAX_GROUPS) throw IOException("Некорректное число групп")
            val loaded = LinkedHashMap<String, GroupRecord>()
            repeat(count) {
                val id = input.readUTF()
                val uuid = try { UUID.fromString(id) } catch (e: IllegalArgumentException) {
                    throw IOException("Некорректный ID группы", e)
                }
                if (uuid.toString() != id) throw IOException("Некорректный ID группы")
                val name = validName(input.readUTF())
                val owner = validId(input.readUTF())
                fun ids(): Set<String> {
                    val size = input.readUnsignedShort()
                    if (size > MAX_GROUP_SIZE) throw IOException("Слишком много участников")
                    val values = List(size) { validId(input.readUTF()) }
                    if (values.toSet().size != size) throw IOException("Повтор ID участника")
                    return values.toSet()
                }
                val members = ids()
                val invited = ids()
                if (owner !in members || members.intersect(invited).isNotEmpty() ||
                    members.size + invited.size > MAX_GROUP_SIZE ||
                    loaded.put(id, GroupRecord(id, name, owner, members, invited)) != null)
                    throw IOException("Некорректное членство группы")
            }
            if (input.available() != 0) throw IOException("Лишние данные в файле групп")
            val participation = HashMap<String, Int>()
            loaded.values.forEach { group ->
                (group.members + group.invited).forEach { member ->
                    val count = (participation[member] ?: 0) + 1
                    if (count > MAX_GROUPS_PER_ID)
                        throw IOException("Слишком много групп у участника")
                    participation[member] = count
                }
            }
            loaded
        }
    }

    private fun write(updated: Map<String, GroupRecord>) {
        val payload = ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            output.writeInt(updated.size)
            for (group in updated.values.sortedBy(GroupRecord::id)) {
                output.writeUTF(group.id); output.writeUTF(group.name); output.writeUTF(group.ownerId)
                for (ids in listOf(group.members, group.invited)) {
                    output.writeShort(ids.size)
                    ids.sorted().forEach(output::writeUTF)
                }
            }
        } }.toByteArray()
        if (payload.size + 32 > MAX_BYTES) throw IOException("Файл групп превышает предел")
        val parent = file.parent
        Files.createDirectories(parent)
        val attrs = if (Files.getFileStore(parent).supportsFileAttributeView("posix"))
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else emptyArray()
        val pending = Files.createTempFile(parent, ".groups-", ".tmp", *attrs)
        try {
            FileChannel.open(pending, WRITE).use { channel ->
                val data = java.nio.ByteBuffer.wrap(payload + MessageDigest.getInstance("SHA-256").digest(payload))
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(pending) }
    }

    private fun validId(raw: String): String = canonicalEnderLinkId(raw)

    private fun validName(raw: String): String = raw.trim().also {
        if (it != raw || it.length !in 1..80 || it.any(Char::isISOControl))
            throw IOException("Название группы: от 1 до 80 символов без управляющих знаков")
    }

    private fun requireOpen() { if (closed) throw IOException("Каталог групп закрыт") }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try { lock.release() } finally { lockChannel.close() }
    }

    companion object {
        private const val MAGIC = 0x454c4731 // ELG1
        private const val MAX_BYTES = 4 * 1024 * 1024
        private const val MAX_GROUPS = 10_000
        private const val MAX_GROUP_SIZE = 256
        private const val MAX_GROUPS_PER_ID = 128
    }
}
