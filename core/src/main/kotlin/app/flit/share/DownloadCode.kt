package app.flit.share

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Ticket for a host-side download: where the host is, which certificate to
 * pin, and the bearer token that opens the opt-in folder.
 *
 * It is a routing instruction, not an identity and not a capability beyond
 * the one token: there is no cloud, account, user name or relay field. The
 * host must be a literal LAN address ([isLanAddress] in [Qr.kt]), so a name
 * that could resolve off-link is refused before any socket is opened.
 */
data class DownloadCode(
    val host: String,
    val port: Int,
    val tls: Boolean,
    val fingerprint: String,
    val token: String,
    val alias: String? = null,
) {
    /**
     * `flit://get?h=..&p=..&s=1&f=..&t=..&a=..` (alias omitted when blank).
     * This contains the live bearer token: hand it to the peer, never to a
     * log or a crash report. [toString] is the safe form for diagnostics.
     */
    fun uri(): String = buildString {
        append("flit://get?h=").append(encode(host))
        append("&p=").append(port)
        append("&s=").append(if (tls) '1' else '0')
        append("&f=").append(encode(fingerprint))
        append("&t=").append(encode(token))
        if (!alias.isNullOrBlank()) append("&a=").append(encode(alias))
    }

    /** Diagnostics-safe: the token is never printed and the pin is truncated. */
    override fun toString(): String =
        "DownloadCode(host=$host, port=$port, tls=$tls, f=${fingerprint.take(12)}, t=<redacted>)"

    companion object {
        private const val PREFIX = "flit://get?"
        private const val MAX_INPUT_CHARS = 4 * 1024
        private const val MAX_HOST_CHARS = 128
        private const val MAX_ALIAS_CHARS = 128

        /**
         * Strict parser for a pasted/scanned download code. Unknown, repeated
         * or missing fields, off-LAN hosts, bad ports, malformed pins and
         * invalid tokens all yield null — there is no partial code to dial.
         * A blank fingerprint is allowed only for a plain-HTTP code, where
         * there is no certificate to pin.
         */
        fun parse(raw: String): DownloadCode? {
            if (raw.length > MAX_INPUT_CHARS) return null
            val text = raw.trim()
            if (!text.lowercase().startsWith(PREFIX)) return null
            val query = text.substring(PREFIX.length)
            if (query.isBlank() || query.any { it.isISOControl() }) return null

            val params = LinkedHashMap<String, String>()
            for (pair in query.split('&')) {
                if (pair.isEmpty()) return null
                val key = pair.substringBefore('=').lowercase()
                if (key.isEmpty() || params.containsKey(key)) return null
                val value = runCatching {
                    URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8.name())
                }.getOrElse { return null }
                params[key] = value
            }
            if (params.keys.any { it !in setOf("h", "p", "s", "f", "t", "a") }) return null

            val host = params["h"]?.trim()?.ifBlank { null } ?: return null
            if (host.length > MAX_HOST_CHARS || !isLanAddress(host)) return null

            val portText = params["p"] ?: return null
            if (portText.isEmpty() || portText.length > 5) return null
            if (portText.any { it !in '0'..'9' }) return null
            if (portText.length > 1 && portText[0] == '0') return null // no octal-looking ports
            val port = portText.toIntOrNull() ?: return null
            if (port !in 1..65_535) return null

            val scheme = params["s"] ?: return null
            if (scheme != "1" && scheme != "0") return null
            val tls = scheme == "1"

            val fingerprint = params["f"]?.trim().orEmpty()
            if (fingerprint.isEmpty()) {
                if (tls) return null // a TLS code without a pin is not a download code
            } else if (!AnnounceAdmission.validFingerprint(fingerprint)) return null

            val token = params["t"]?.trim().orEmpty()
            if (!DownloadToken.valid(token)) return null

            val alias = params["a"]?.trim()?.ifBlank { null }
            if (alias != null && (alias.length > MAX_ALIAS_CHARS || alias.any { it.isISOControl() })) return null

            return DownloadCode(host, port, tls, fingerprint, token, alias)
        }

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
