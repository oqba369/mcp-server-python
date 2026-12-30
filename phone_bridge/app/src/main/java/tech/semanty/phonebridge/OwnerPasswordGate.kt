package tech.semanty.phonebridge

import android.content.SharedPreferences
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal interface OwnerPasswordStore {
    fun get(key: String): String?
    fun update(values: Map<String, String> = emptyMap(), removeKeys: Set<String> = emptySet())
}

internal class SharedPreferencesOwnerPasswordStore(
    private val preferences: SharedPreferences
) : OwnerPasswordStore {
    override fun get(key: String): String? = preferences.getString(key, null)

    override fun update(values: Map<String, String>, removeKeys: Set<String>) {
        val editor = preferences.edit()
        removeKeys.forEach { editor.remove(it) }
        values.forEach { (key, value) -> editor.putString(key, value) }
        check(editor.commit()) { "Could not persist owner-security settings." }
    }
}

internal class OwnerPasswordGate(
    private val store: OwnerPasswordStore,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val secureRandom: SecureRandom = SecureRandom()
) {
    private val sourceLocks = ConcurrentHashMap<String, Any>()
    enum class Status { SUCCESS, INCORRECT, LOCKED, NOT_CONFIGURED }

    data class Verification(
        val status: Status,
        val attemptsRemaining: Int = 0,
        val lockedUntilMillis: Long = 0L
    )

    fun isConfigured(): Boolean =
        !store.get(PASSWORD_HASH_KEY).isNullOrBlank() &&
            !store.get(PASSWORD_SALT_KEY).isNullOrBlank()

    fun configurePassword(password: String) {
        require(password.length in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) {
            "Choose a password between 12 and 128 characters."
        }
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val hash = derive(password, salt)
        store.update(
            mapOf(
                PASSWORD_SALT_KEY to encode(salt),
                PASSWORD_HASH_KEY to encode(hash),
                PASSWORD_ITERATIONS_KEY to PBKDF2_ITERATIONS.toString()
            )
        )
    }

    fun verify(sourceIdentity: String, password: String): Verification {
        val encodedSalt = store.get(PASSWORD_SALT_KEY)
        val encodedHash = store.get(PASSWORD_HASH_KEY)
        if (encodedSalt.isNullOrBlank() || encodedHash.isNullOrBlank()) {
            return Verification(Status.NOT_CONFIGURED)
        }

        val source = sourceFingerprint(sourceIdentity)
        return synchronized(sourceLocks.computeIfAbsent(source) { Any() }) {
            val failuresKey = FAILURES_PREFIX + source
            val lockedKey = LOCKED_UNTIL_PREFIX + source
            val now = nowMillis()
            val lockedUntil = store.get(lockedKey)?.toLongOrNull() ?: 0L

            if (lockedUntil > now) {
                return@synchronized Verification(Status.LOCKED, lockedUntilMillis = lockedUntil)
            }

            var failures = store.get(failuresKey)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            if (lockedUntil != 0L) {
                failures = 0
                store.update(mapOf(failuresKey to "0"), setOf(lockedKey))
            }

            val salt = decode(encodedSalt)
            val expectedHash = decode(encodedHash)
            val iterations = store.get(PASSWORD_ITERATIONS_KEY)?.toIntOrNull()
                ?.takeIf { it in MIN_PBKDF2_ITERATIONS..MAX_PBKDF2_ITERATIONS }
                ?: PBKDF2_ITERATIONS
            val actualHash = derive(password, salt, iterations)

            if (MessageDigest.isEqual(expectedHash, actualHash)) {
                store.update(mapOf(failuresKey to "0"), setOf(lockedKey))
                return@synchronized Verification(Status.SUCCESS)
            }

            failures += 1
            if (failures >= MAX_ATTEMPTS) {
                val until = now + LOCKOUT_MILLIS
                store.update(
                    mapOf(failuresKey to MAX_ATTEMPTS.toString(), lockedKey to until.toString())
                )
                Verification(Status.LOCKED, lockedUntilMillis = until)
            } else {
                store.update(mapOf(failuresKey to failures.toString()))
                Verification(Status.INCORRECT, attemptsRemaining = MAX_ATTEMPTS - failures)
            }
        }
    }

    fun sourceFingerprint(sourceIdentity: String): String {
        val normalized = sourceIdentity.trim().ifEmpty { "unknown-source" }
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int = PBKDF2_ITERATIONS): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun encode(value: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value)

    private fun decode(value: String): ByteArray =
        Base64.getUrlDecoder().decode(value)

    companion object {
        const val MIN_PASSWORD_LENGTH = 12
        const val MAX_PASSWORD_LENGTH = 128
        const val MAX_ATTEMPTS = 3
        const val LOCKOUT_MILLIS = 60L * 60L * 1000L
        private const val SALT_BYTES = 16
        private const val HASH_BITS = 256
        private const val PBKDF2_ITERATIONS = 210_000
        private const val MIN_PBKDF2_ITERATIONS = 100_000
        private const val MAX_PBKDF2_ITERATIONS = 1_000_000
        private const val PASSWORD_SALT_KEY = "oauth_owner_password_salt_v1"
        private const val PASSWORD_HASH_KEY = "oauth_owner_password_hash_v1"
        private const val PASSWORD_ITERATIONS_KEY = "oauth_owner_password_iterations_v1"
        private const val FAILURES_PREFIX = "oauth_owner_failures_v1_"
        private const val LOCKED_UNTIL_PREFIX = "oauth_owner_locked_until_v1_"
    }
}

internal class ApprovalTicketRegistry(
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private data class Ticket(
        val requestId: String,
        val sourceFingerprint: String,
        val expiresAtMillis: Long
    )

    private val tickets = ConcurrentHashMap<String, Ticket>()

    fun issue(
        token: String,
        requestId: String,
        sourceFingerprint: String,
        lifetimeMillis: Long = DEFAULT_TICKET_LIFETIME_MILLIS
    ) {
        tickets[token] = Ticket(requestId, sourceFingerprint, nowMillis() + lifetimeMillis)
    }

    fun consume(token: String, requestId: String, sourceFingerprint: String): Boolean {
        val ticket = tickets[token] ?: return false
        if (ticket.expiresAtMillis <= nowMillis() ||
            ticket.requestId != requestId ||
            ticket.sourceFingerprint != sourceFingerprint
        ) {
            if (ticket.expiresAtMillis <= nowMillis()) tickets.remove(token, ticket)
            return false
        }
        return tickets.remove(token, ticket)
    }

    companion object {
        const val DEFAULT_TICKET_LIFETIME_MILLIS = 5L * 60L * 1000L
    }
}
