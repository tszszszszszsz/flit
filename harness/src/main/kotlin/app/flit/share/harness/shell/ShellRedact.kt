package app.flit.share.harness.shell

/**
 * Pure redaction choke point for every shell surface before text reaches an
 * output sink. Nothing here reads the environment, a terminal or the clock.
 *
 * The mask is the one `DownloadCode.toString()` uses, so a redacted line never
 * carries a bearer value. [scrub] runs a fixed, fail-closed order:
 *
 * 1. bound the input and delete ISO control bytes, so a value cannot be hidden
 *    by interleaving bytes or by appending an unbounded tail;
 * 2. mask registered secrets, longest-first, before any structural rewrite --
 *    a secret that is itself a 64-hex pin or a ticket token must be fully
 *    masked, never shortened to a 12-character fragment;
 * 3. mask the token field of a pasted `flit://get` ticket URI;
 * 4. shorten any remaining long hex pin to [FP_CHARS] characters.
 *
 * Every step is idempotent: scrubbing an already redacted line changes nothing.
 */
object ShellRedact {
    /** Same mask as the one-shot diagnostic form; safe to assert in tests. */
    const val MASK: String = "<redacted>"

    private const val MAX_INPUT_CHARS = 4 * 1024
    private const val FP_CHARS = 12

    /** `DownloadCode.uri()` writes `?t=`/`&t=`, and pasted tickets have that shape. */
    private val TOKEN_FIELD = Regex("""([?&]t=)[^&\s]+""")

    /** A run of 64 or more hex digits is a pin; longer runs are over-masked safely. */
    private val LONG_HEX = Regex("""[0-9a-fA-F]{64,}""")

    /**
     * Return a bounded, line-oriented, secret-free form of [text].
     *
     * Control bytes are removed before matching, blank secrets are ignored, and
     * registered secrets are replaced longest-first so a prefix cannot shadow a
     * longer value. No input throws and no secret is emitted in clear text.
     */
    fun scrub(text: String, secrets: Collection<String>): String {
        // Bound only AFTER masking: a secret straddling an early cutoff would
        // otherwise lose its tail and leak its prefix in clear text.
        // Colour styling is applied after scrubbing by the caller, so stripping
        // every control byte here cannot corrupt an SGR sequence.
        val plain = text.filter { ch -> !ch.isISOControl() }

        // Secrets first: a registered 64-hex key must be fully masked, not
        // shortened, and a registered ticket URI must lose its token and pin.
        val withoutSecrets = secrets.asSequence()
            .map { secret -> secret.filter { ch -> !ch.isISOControl() } }
            .filter { it.isNotBlank() && !MASK.contains(it) }
            .sortedByDescending { it.length }
            .fold(plain) { acc, secret -> acc.replace(secret, MASK) }

        val withoutTokens = TOKEN_FIELD.replace(withoutSecrets) { match ->
            match.groupValues[1] + MASK
        }
        val masked = LONG_HEX.replace(withoutTokens) { match ->
            match.value.take(FP_CHARS)
        }
        return masked.take(MAX_INPUT_CHARS)
    }

    /** Diagnostics form: at most 12 characters of a fingerprint, controls removed. */
    fun shortFp(fp: String): String = fp.filter { ch -> !ch.isISOControl() }.take(FP_CHARS)
}
