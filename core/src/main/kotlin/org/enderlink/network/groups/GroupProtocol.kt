package org.enderlink.network.groups

import org.enderlink.network.iroh.SignedProof
import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID

/** ELG2 invitation commands; ELG3 adds password-protected CREATE and JOIN. Results remain ELG2. */
data class GroupRequest(
    val operation: Operation,
    val nonce: ByteArray,
    val signerId: String,
    val groupId: String = "",
    val targetId: String = "",
    val name: String = "",
    val password: String = "",
) {
    enum class Operation { LIST, CREATE, INVITE, ACCEPT, LEAVE, REVOKE, DELETE, JOIN }

    override fun toString() = "GroupRequest(operation=$operation, signerId=$signerId, groupId=$groupId)"
}

data class GroupView(
    val id: String,
    val name: String,
    val ownerId: String,
    val accepted: Boolean,
    val members: Set<String>,
    val invited: Set<String>,
)

data class GroupResult(val groups: List<GroupView>, val allowedPeers: Set<String>)

object GroupProtocol {
    private const val MAGIC = 0x454c4732 // ELG2; distinct from the ELG1 disk snapshot.
    private const val PASSWORD_MAGIC = 0x454c4733 // ELG3
    const val MAX_REQUEST = 1024
    const val MAX_RESPONSE = 4 * 1024 * 1024
    private const val MAX_GROUPS = 128
    private const val MAX_MEMBERS = 256

    fun encode(request: GroupRequest): ByteArray {
        validate(request)
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            val passwordRequest = request.password.isNotEmpty() || request.operation == GroupRequest.Operation.JOIN
            out.writeInt(if (passwordRequest) PASSWORD_MAGIC else MAGIC)
            out.writeByte(request.operation.ordinal)
            out.write(request.nonce)
            out.writeUTF(request.signerId)
            out.writeUTF(request.groupId)
            out.writeUTF(request.targetId)
            out.writeUTF(request.name)
            if (passwordRequest) out.writeUTF(request.password)
        } }.toByteArray().also { require(it.size <= MAX_REQUEST) }
    }

    fun decode(bytes: ByteArray): GroupRequest {
        if (bytes.size > MAX_REQUEST) throw IOException("Слишком большой запрос групп")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = input.readInt()
            if (magic != MAGIC && magic != PASSWORD_MAGIC) throw IOException("Неподдерживаемый протокол групп; обновите координатор и клиент")
            val operation = GroupRequest.Operation.entries.getOrNull(input.readUnsignedByte())
                ?: throw IOException("Неизвестная операция групп")
            val nonce = ByteArray(32).also(input::readFully)
            if (magic == MAGIC && operation == GroupRequest.Operation.JOIN) throw IOException("Вступление по паролю требует ELG3")
            val request = GroupRequest(operation, nonce, input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF(),
                if (magic == PASSWORD_MAGIC) input.readUTF() else "")
            if (input.available() != 0) throw IOException("Лишние данные запроса групп")
            validate(request)
            request
        }
    }

    fun signed(payload: ByteArray, signature: ByteArray): ByteArray = SignedProof.encode(payload, signature, MAX_REQUEST)

    fun verifySigned(bytes: ByteArray): GroupRequest {
        val (payload, signature) = SignedProof.decode(bytes, MAX_REQUEST)
        val request = decode(payload)
        SignedProof.verify(request.signerId, payload, signature)
        return request
    }

    fun encodeResult(result: GroupResult): ByteArray {
        require(result.groups.size <= MAX_GROUPS && result.allowedPeers.size <= MAX_GROUPS * MAX_MEMBERS)
        return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeShort(result.groups.size)
            result.groups.forEach { group ->
                out.writeUTF(group.id); out.writeUTF(group.name); out.writeUTF(group.ownerId)
                out.writeBoolean(group.accepted)
                writeIds(out, group.members)
                writeIds(out, group.invited)
            }
            writeIds(out, result.allowedPeers, MAX_GROUPS * MAX_MEMBERS)
        } }.toByteArray().also { if (it.size > MAX_RESPONSE) throw IOException("Слишком большой ответ групп") }
    }

    fun decodeResult(bytes: ByteArray): GroupResult {
        if (bytes.size > MAX_RESPONSE) throw IOException("Слишком большой ответ групп")
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Неподдерживаемый ответ групп")
            val count = input.readUnsignedShort()
            if (count > MAX_GROUPS) throw IOException("Слишком много групп")
            val groups = List(count) {
                val id = groupId(input.readUTF())
                val name = groupName(input.readUTF())
                val owner = canonicalEnderLinkId(input.readUTF())
                val accepted = input.readBoolean()
                val members = readIds(input, MAX_MEMBERS)
                val invited = readIds(input, MAX_MEMBERS)
                if (members.size + invited.size > MAX_MEMBERS || accepted && owner !in members ||
                    !accepted && (members.isNotEmpty() || invited.isNotEmpty()))
                    throw IOException("Некорректный состав группы")
                GroupView(id, name, owner, accepted, members, invited)
            }
            val peers = readIds(input, MAX_GROUPS * MAX_MEMBERS)
            if (input.available() != 0 || groups.map(GroupView::id).toSet().size != count)
                throw IOException("Некорректный ответ групп")
            GroupResult(groups, peers)
        }
    }

    private fun validate(request: GroupRequest) {
        if (request.nonce.size != 32) throw IOException("Неверный проверочный код")
        canonicalEnderLinkId(request.signerId)
        if (request.password.isNotEmpty() && request.operation !in setOf(GroupRequest.Operation.CREATE, GroupRequest.Operation.JOIN))
            throw IOException("Лишний пароль в запросе групп")
        if (request.password.length > 128 || request.password.any(Char::isISOControl) ||
            request.operation == GroupRequest.Operation.JOIN && request.password.isEmpty())
            throw IOException("Пароль сети: от 1 до 128 символов без управляющих знаков")
        when (request.operation) {
            GroupRequest.Operation.LIST -> if (request.groupId.isNotEmpty() || request.targetId.isNotEmpty() || request.name.isNotEmpty())
                throw IOException("Некорректный список групп")
            GroupRequest.Operation.CREATE -> if (request.groupId.isNotEmpty() || request.targetId.isNotEmpty())
                throw IOException("Некорректное создание группы") else groupName(request.name)
            GroupRequest.Operation.INVITE, GroupRequest.Operation.REVOKE -> {
                groupId(request.groupId); canonicalEnderLinkId(request.targetId)
                if (request.name.isNotEmpty()) throw IOException("Лишнее название группы")
            }
            else -> {
                groupId(request.groupId)
                if (request.targetId.isNotEmpty() || request.name.isNotEmpty()) throw IOException("Лишние поля запроса групп")
            }
        }
    }

    private fun writeIds(out: DataOutputStream, ids: Set<String>, limit: Int = MAX_MEMBERS) {
        if (ids.size > limit) throw IOException("Слишком много участников")
        out.writeShort(ids.size)
        ids.sorted().forEach { out.writeUTF(canonicalEnderLinkId(it)) }
    }

    private fun readIds(input: DataInputStream, limit: Int): Set<String> {
        val count = input.readUnsignedShort()
        if (count > limit) throw IOException("Слишком много участников")
        val ids = List(count) { canonicalEnderLinkId(input.readUTF()) }.toSet()
        if (ids.size != count) throw IOException("Повтор ID участника")
        return ids
    }

    private fun groupId(raw: String): String {
        val id = try { UUID.fromString(raw) } catch (e: IllegalArgumentException) {
            throw IOException("Некорректный ID группы", e)
        }
        if (id.toString() != raw) throw IOException("Некорректный ID группы")
        return raw
    }

    private fun groupName(raw: String): String {
        if (raw != raw.trim() || raw.length !in 1..80 || raw.any(Char::isISOControl))
            throw IOException("Некорректное название группы")
        return raw
    }
}
