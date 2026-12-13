package com.lzzyha.rcam.core

import java.security.MessageDigest
import java.security.SecureRandom

/** Storage abstraction so the auth logic can be unit tested without Android. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}

class MemoryStore : KeyValueStore {
    private val map = HashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

enum class PairOutcome { OK, BAD_PIN, RATE_LIMITED }

/**
 * Pairing PIN + bearer token handling.
 *
 * The token is long lived (until rotated) and stored on the device, the PIN is a
 * short numeric code shown on the camera screen and rotated on every launch.
 */
class AuthManager(
    private val store: KeyValueStore,
    private val random: SecureRandom = SecureRandom(),
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var token: String = store.getString(KEY_TOKEN)?.takeIf { it.length >= 32 } ?: newToken().also {
        store.putString(KEY_TOKEN, it)
    }
    private var pin: String = newPin()
    private val failures = ArrayDeque<Long>()

    fun currentToken(): String = synchronized(lock) { token }

    fun currentPin(): String = synchronized(lock) { pin }

    fun newPinNow(): String = synchronized(lock) {
        pin = newPin()
        pin
    }

    fun rotateToken(): String = synchronized(lock) {
        token = newToken()
        store.putString(KEY_TOKEN, token)
        token
    }

    fun isAuthorized(request: HttpRequest): Boolean {
        // `?t=` exists so plain <img>/<video> tags in the web UI and in the WeChat
        // mini program can load media without being able to set headers.
        val candidate = request.bearerToken ?: request.param("t")?.takeIf { it.isNotBlank() } ?: return false
        return isTokenValid(candidate)
    }

    /** Checks a stored bearer token, used by the BLE channel for re-pairing without the PIN. */
    fun isTokenValid(candidate: String): Boolean =
        candidate.length >= 32 && constantTimeEquals(candidate, currentToken())

    fun pair(pinCandidate: String, nowMs: Long = now()): PairOutcome = synchronized(lock) {
        while (failures.isNotEmpty() && nowMs - failures.first() > WINDOW_MS) failures.removeFirst()
        if (failures.size >= MAX_FAILURES) return PairOutcome.RATE_LIMITED
        val ok = constantTimeEquals(pinCandidate.trim(), pin)
        if (!ok) {
            failures.addLast(nowMs)
            return PairOutcome.BAD_PIN
        }
        failures.clear()
        pin = newPin()
        PairOutcome.OK
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return bytes.joinToString("") { String.format("%02x", it) }
    }

    private fun newPin(): String = String.format("%06d", random.nextInt(1_000_000))

    private fun constantTimeEquals(a: String, b: String): Boolean = MessageDigest.isEqual(
        a.toByteArray(Charsets.UTF_8),
        b.toByteArray(Charsets.UTF_8),
    )

    companion object {
        private const val KEY_TOKEN = "auth.token"
        private const val MAX_FAILURES = 8
        private const val WINDOW_MS = 60_000L
    }
}