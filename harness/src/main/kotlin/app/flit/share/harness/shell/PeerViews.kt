package app.flit.share.harness.shell

/**
 * Pure renderers for the near-peer views used by `peers`, `find`, `use` and `info`.
 *
 * Every entry point reads only its injected arguments and writes only through the
 * injected [out] sink. Nothing here reads the environment, the clock or a socket,
 * and nothing starts a job or changes session state.
 *
 * Sanitization is fail-closed and happens before any [Theme.render] call:
 *  - ISO control bytes (including ESC) are deleted from every peer field first, so
 *    an interleaved byte cannot hide a forbidden shape;
 *  - a fingerprint is shortened to [FP_CHARS] characters on every row. The only
 *    exception is [detail] with `fullFp = true` **and** an interactive theme, and
 *    even then the value must be a canonical 64-hex pin;
 *  - no peer field is echoed raw: URI/path separators, token fields, long hex runs
 *    and version claims are replaced by one fixed placeholder;
 *  - the announced peer [DiscoveredPeer.version] is never printed;
 *  - all styled spans go through [Theme.render], whose PLAIN mode emits no ESC;
 *  - no selector token reaches these views, so an error path cannot echo one;
 *  - [findBegin] prints the caller's real [waitMs], never a fixed deadline.
 */
object PeerViews {

    private const val FP_CHARS = 12
    private const val MAX_FP = 64
    private const val MAX_FIELD = 48
    private const val UNKNOWN = "?"

    /** A run of 64 or more hex digits is a pin; it must never reach a display field. */
    private val LONG_HEX = Regex("""[0-9a-fA-F]{64,}""")
    private val SGR_REMNANT = Regex("""\[[0-9;?]*[A-Za-z]""")

    /**
     * A version claim smuggled into announced text. The dotted form is guarded by
     * lookarounds so a dotted-quad IP such as 192.168.1.7 is not read as a version.
     */
    private val VERSION_CLAIM = Regex(
        """\b(?:version|ver|v)[-_\s]*\d+(?:\.\d+){1,3}\b|(?<![\d.])\d+\.\d+\.\d+(?![\d.])""",
        RegexOption.IGNORE_CASE,
    )

    /** Numbered, bounded roster. The row number is the selector for `use`/`info`. */
    fun roster(peers: List<DiscoveredPeer>, theme: Theme, out: (String) -> Unit) {
        out(theme.render(Tone.HEADING, "Nearby devices (${peers.size})"))
        peers.forEachIndexed { index, peer ->
            val number = theme.render(Tone.LABEL, "${index + 1}.")
            val alias = theme.render(Tone.VALUE, safe(peer.alias))
            val endpoint = theme.render(Tone.PLAIN, "${safe(peer.ip, endpoint = true)}:${peer.port}")
            val fp = theme.render(Tone.MUTED, "fp=${fingerprintOf(peer, false)}")
            val flags = flagsOf(peer, theme)
            out("  $number $alias  $endpoint  $fp$flags")
        }
    }

    /**
     * One peer, one field per line. A full fingerprint is rendered only when
     * [fullFp] is explicitly true on a terminal, and only if the stored value is
     * a canonical 64-hex pin. PLAIN stays at [FP_CHARS] characters so no full pin
     * reaches a redirected sink.
     */
    fun detail(peer: DiscoveredPeer, fullFp: Boolean, theme: Theme, out: (String) -> Unit) {
        val showFull = fullFp && theme.interactive
        out(theme.render(Tone.HEADING, "Peer detail"))
        out(row(theme, "alias", safe(peer.alias)))
        out(row(theme, "endpoint", "${safe(peer.ip, endpoint = true)}:${peer.port}"))
        out(row(theme, "transport", if (peer.tls) "LAN TLS" else "LAN"))
        out(row(theme, "device", peer.deviceType?.let(::safe) ?: UNKNOWN))
        out(row(theme, "fingerprint", fingerprintOf(peer, showFull)))
        out(row(theme, "trust", trustOf(peer)))
    }

    /** Four bounded guidance lines for a roster with no visible peers. */
    fun empty(out: (String) -> Unit) {
        out("No nearby devices yet.")
        out("Start a share with `serve` or `host` on the other device.")
        out("Peers that do not announce stay hidden until they start a share.")
        out("Run `find --wait 8` to listen again.")
    }

    /**
     * Fixed body for an unresolved selector. Lists short fingerprints only and
     * never echoes the token that produced the ambiguity.
     */
    fun ambiguous(matches: List<DiscoveredPeer>, out: (String) -> Unit) {
        out("Multiple peers match that selector.")
        out("Refine the selector and try again:")
        matches.forEachIndexed { index, peer ->
            out("  ${index + 1}. ${safe(peer.alias)}  ${fingerprintOf(peer, false)}")
        }
    }

    /**
     * Bounded `find` start line. [waitMs] is the real deadline supplied by the
     * caller and is always printed verbatim; no fixed 8-second claim is made.
     */
    fun findBegin(waitMs: Long, theme: Theme, out: (String) -> Unit) {
        out(
            theme.render(
                Tone.VALUE,
                "Listening for peers ($waitMs ms, listen-only, no announce, no register)...",
            ),
        )
    }

    /** Result of one bounded `find`: the same cache, rendered as roster or empty. */
    fun findResult(peers: List<DiscoveredPeer>, theme: Theme, out: (String) -> Unit) {
        val summary = if (peers.size == 1) "Find finished: 1 peer." else "Find finished: ${peers.size} peers."
        out(theme.render(Tone.MUTED, summary))
        if (peers.isEmpty()) empty(out) else roster(peers, theme, out)
    }

    private fun row(theme: Theme, label: String, value: String): String {
        val key = theme.render(Tone.LABEL, label.padEnd(11))
        val text = theme.render(Tone.VALUE, value)
        return "  $key  $text"
    }

    private fun flagsOf(peer: DiscoveredPeer, theme: Theme): String {
        val parts = ArrayList<String>(2)
        if (peer.tls) parts.add(theme.render(Tone.MUTED, "tls"))
        if (peer.provenance == PinProvenance.UNVERIFIED_ANNOUNCE) {
            parts.add(theme.render(Tone.WARN, "unverified"))
        }
        return if (parts.isEmpty()) "" else "  " + parts.joinToString(" ")
    }

    private fun trustOf(peer: DiscoveredPeer): String = when (peer.provenance) {
        PinProvenance.UNVERIFIED_ANNOUNCE -> "unverified"
        PinProvenance.QR -> "qr"
        PinProvenance.TYPED -> "typed"
        PinProvenance.STORED -> "stored"
    }

    /**
     * At most [FP_CHARS] characters on every row, including PLAIN detail. A longer
     * value is emitted only for the single opted-in detail row and only when it is
     * a canonical pin; otherwise it falls back to the short form.
     */
    private fun fingerprintOf(peer: DiscoveredPeer, full: Boolean): String {
        val raw = peer.fingerprint.filter { !it.isISOControl() }.trim()
        if (raw.isEmpty() || raw.length > MAX_FP) return UNKNOWN
        if (raw.any {
                it.isWhitespace() || it == ':' || it == '/' || it == '\\' ||
                it == '?' || it == '&' || it == '#' || it == ';' || it == '~'
            }
        ) return UNKNOWN
        if (full && isCanonicalPin(raw)) return raw
        return ShellRedact.shortFp(raw)
    }

    private fun isCanonicalPin(raw: String): Boolean =
        raw.length == MAX_FP && raw.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /**
     * One display field: printable, bounded, and free of URI, path, token, pin and
     * version shapes. [endpoint] relaxes only the colon rule so an IPv6 address can
     * still be displayed; everywhere else a colon denotes a scheme or a drive.
     */
    private fun safe(text: String?, endpoint: Boolean = false): String {
        if (text.isNullOrEmpty()) return UNKNOWN
        val plain = text.filter { !it.isISOControl() }.trim()
        if (plain.isEmpty()) return UNKNOWN
        if (LONG_HEX.containsMatchIn(plain) || VERSION_CLAIM.containsMatchIn(plain)) return UNKNOWN
        // A control-stripped SGR sequence can leave a `[31m` remnant.
        if (SGR_REMNANT.containsMatchIn(plain)) return UNKNOWN
        // Rejecting every query/path separator also removes `?t=`, `&t=`, `#t=`
        // and `;t=` token fields, including encoded or oddly-cased variants.
        if (plain.contains("://") || plain.contains('/') || plain.contains('\\') ||
            plain.contains('~') || plain.contains('?') || plain.contains('&') ||
            plain.contains('#') || plain.contains(';')
        ) return UNKNOWN
        if (!endpoint && plain.contains(':')) return UNKNOWN
        return plain.take(MAX_FIELD)
    }
}
