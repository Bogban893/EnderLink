package org.enderlink.coordinator

import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Versioned verifier stored only on the server. Plain passwords are never persisted or returned. */
internal object NetworkPassword {
    private const val ITERATIONS = 210_000
    private const val PREFIX = "pbkdf2-sha256-v1"

    fun create(password: String): String {
        validate(password)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val encoder = Base64.getEncoder()
        return "$PREFIX:${encoder.encodeToString(salt)}:${encoder.encodeToString(derive(password, salt))}"
    }

    fun matches(password: String, verifier: String): Boolean {
        validate(password)
        val (salt, expected) = decode(verifier)
        return MessageDigest.isEqual(expected, derive(password, salt))
    }

    fun validateVerifier(verifier: String) { if (verifier.isNotEmpty()) decode(verifier) }

    private fun decode(verifier: String): Pair<ByteArray, ByteArray> {
        val parts = verifier.split(':')
        if (parts.size != 3 || parts[0] != PREFIX) throw IOException("Неподдерживаемый формат пароля сети")
        try {
            val salt = Base64.getDecoder().decode(parts[1])
            val hash = Base64.getDecoder().decode(parts[2])
            if (salt.size != 16 || hash.size != 32) throw IOException("Повреждён пароль сети")
            return salt to hash
        } catch (error: IllegalArgumentException) { throw IOException("Повреждён пароль сети", error) }
    }

    private fun validate(password: String) {
        if (password.length !in 1..128 || password.any(Char::isISOControl))
            throw IOException("Пароль сети: от 1 до 128 символов без управляющих знаков")
    }

    private fun derive(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
}
