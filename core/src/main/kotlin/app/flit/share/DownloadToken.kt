package app.flit.share

import app.flit.share.protocol.relay.RelayCore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Per-host session bearer token for the opt-in, host-side download service.
 * The same value authorizes every request until the host rotates it; it is
 * printed once at startup and never logged again.
 *
 * A token is a local secret: it is minted on the host, handed to the other
 * side out of band (text / scan), and never sent to an account, cloud or
 * relay. 16 random bytes encoded as unpadded base64url is exactly [CHARS]
 * characters and has 128 bits of entropy, so guessing one is not a shortcut
 * around the host's gate.
 *
 * All comparisons use [MessageDigest.isEqual], which compares equal-length
 * byte arrays without an early exit on the first differing byte. Tokens have
 * a fixed length, so the length check leaks nothing secret. Strongness is
 * judged by the same [RelayCore.isStrongToken] rule the relay uses, so a
 * short or low-diversity value can never open a download.
 */
object DownloadToken {
    /** 16 random bytes, base64url without padding. */
    const val CHARS = 22

    private const val BYTES = 16
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    /**
     * A fresh, URL-safe, strong token. Callers own it; nothing here keeps a
     * copy. Rejection sampling keeps the strongness guarantee unconditional
     * (a 22-char draw can, vanishingly rarely, have too few distinct chars).
     */
    fun mint(): String {
        while (true) {
            val seed = ByteArray(BYTES)
            random.nextBytes(seed)
            val candidate = encoder.encodeToString(seed)
            if (valid(candidate)) return candidate
        }
    }

    /** True only for the exact wire alphabet, length and strongness we mint. */
    fun valid(value: String): Boolean {
        if (value.length != CHARS) return false
        if (!value.all { c ->
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_'
            }
        ) return false
        return RelayCore.isStrongToken(value)
    }

    /** Constant-time equality; null/blank is never equal to anything. */
    fun same(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8),
        )
    }
}
