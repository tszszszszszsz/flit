package app.flit.share.harness.shell

import java.util.Locale

/**
 * Closed consent tiers for the W4 social and optional shell verbs.
 *
 * This is a pure policy seam: it owns no state, opens no socket, writes no file,
 * starts no job and calls `exitProcess` nowhere. Every exported action returns an
 * injected-sink status (0 allowed, 2 refused) and reaches the caller through the
 * supplied [ReplIo]. The caller stays responsible for the actual action; a refusal
 * means the caller must not invoke its injected seam.
 *
 * ## Closed tier table (D9 / roadmap decision 9)
 *
 * - [Tier.READ] and [Tier.LOCAL_WRITE] need no confirmation: they either display
 *   state or produce a local, instruction-only copy.
 * - [Tier.EXCHANGE] accepts a typed `--yes` off a TTY. On a TTY it requires one
 *   affirmative answer, and `--yes` alone never substitutes for that answer.
 * - [Tier.PRIVILEGED] and [Tier.DESTRUCTIVE] require a TTY. A typed `--yes` off a
 *   TTY is never enough. The one recorded exception is `panic send`, which accepts
 *   a typed `--yes` (D9); `courier sweep` deliberately does not.
 *
 * Every registered W4 verb appears in exactly one tier. `circle rekey` is not a
 * verb: it has no entry and is refused like any other unknown name. There is no
 * cached consent -- each call asks afresh, and a prior `--yes` or affirmative
 * answer never carries into the next call.
 *
 * ## Output discipline
 *
 * Only fixed strings reach a sink. No argument, token, pin, version, tag, ticket
 * or selector is ever echoed, and every line goes through
 * [Theme.renderSafe] with the caller's secrets, so a plain theme emits no ESC and
 * no bearer value. No new dependency is introduced: only the Kotlin/JDK standard
 * library and the existing shell seams are used.
 */
object ShellSocialGateGuard {

    /** Consent tier of one registered verb. */
    enum class Tier { READ, LOCAL_WRITE, EXCHANGE, PRIVILEGED, DESTRUCTIVE }

    // Fixed messages only. None carries a verb argument, token, pin, version,
    // tag, ticket, selector, slogan or terminal escape byte.
    private const val QUESTION = "confirm action? [y/N]"
    private const val UNKNOWN = "unknown action"
    private const val NEED_TYPED_YES = "confirmation requires --yes in a non-TTY session"
    private const val NEED_TTY = "tty required for this action"
    private const val DECLINED = "cancelled; nothing changed"

    private const val MAX_NAME_CHARS = 64

    /**
     * The closed table, keyed by canonical `"group verb"` names. Insertion order
     * is registration order; no verb is present twice and no unregistered verb
     * (notably `circle rekey`) resolves to a tier.
     */
    private val TIERS: Map<String, Tier> = linkedMapOf(
        // Circle. Governance and peer-facing verbs need confirmation. Publishing
        // a receipt posts a signed event, so it is EXCHANGE, not READ. There is
        // no rekey verb.
        "circle create" to Tier.EXCHANGE,
        "circle join" to Tier.EXCHANGE,
        "circle post" to Tier.EXCHANGE,
        "circle poll" to Tier.EXCHANGE,
        "circle vote" to Tier.EXCHANGE,
        "circle file" to Tier.EXCHANGE,
        "circle receipt" to Tier.EXCHANGE,
        "circle pad" to Tier.EXCHANGE,
        "circle role" to Tier.PRIVILEGED,
        "circle kick" to Tier.DESTRUCTIVE,
        "circle leave" to Tier.DESTRUCTIVE,
        "circle sync" to Tier.EXCHANGE,

        // Courier. Bag copy is instruction-only; receive exchanges bytes; sweep
        // is destructive and never accepts a typed --yes off a TTY.
        "courier drop" to Tier.LOCAL_WRITE,
        "courier carry" to Tier.LOCAL_WRITE,
        "courier receive" to Tier.EXCHANGE,
        "courier status" to Tier.READ,
        "courier sweep" to Tier.DESTRUCTIVE,

        // Parcel. Frame and bag copies stay local; nothing is sent or opened.
        "parcel encode" to Tier.LOCAL_WRITE,
        "parcel decode" to Tier.LOCAL_WRITE,

        // Gates and trust. Display is a read; pairing and trusting write state.
        "gates" to Tier.READ,
        "trust" to Tier.PRIVILEGED,
        "pair" to Tier.EXCHANGE,

        // QR. Showing a label is read-only; scanning and adding need consent, and
        // adding a trust anchor needs a TTY.
        "qr" to Tier.READ,
        "qr show" to Tier.READ,
        "qr scan" to Tier.EXCHANGE,
        "qr add" to Tier.PRIVILEGED,

        // Relay is opt-in and last. Setup prints fixed guidance and starts no
        // daemon or dial, so it is a read; status is informational too.
        "relay" to Tier.READ,
        "relay setup" to Tier.READ,
        "relay status" to Tier.READ,

        // Panic is informational except for send, which is destructive but is
        // the single recorded typed-yes-off-TTY exception.
        "panic" to Tier.READ,
        "panic banner" to Tier.READ,
        "panic send" to Tier.DESTRUCTIVE,
    )

    /** The single D9 exception: a destructive verb that accepts a typed --yes. */
    private val TYPED_YES_OVERRIDE: Set<String> = setOf("panic send")

    /** Every canonical verb name, in registration order. */
    fun verbs(): Set<String> = TIERS.keys.toSet()

    /** Every canonical verb name assigned to [tier]. */
    fun verbs(tier: Tier): Set<String> = TIERS.filterValues { it == tier }.keys.toSet()

    /** Tier of a canonical name, or null when the name is not registered. */
    fun tierOf(name: String): Tier? = normalize(name)?.let { TIERS[it] }

    /** Tier of an already-tokenised command, or null when it is not registered. */
    fun tierOf(tokens: List<String>): Tier? = canonicalOf(tokens)?.let { TIERS[it] }

    /**
     * Enforce consent for one canonical [name]. Returns 0 when the caller may
     * proceed and 2 on refusal. [yesFlag] is the parsed `typed --yes`; it is used
     * only where policy permits it and is never emitted.
     */
    fun consent(
        name: String,
        io: ReplIo,
        theme: Theme,
        yesFlag: Boolean = false,
        secrets: Collection<String> = emptyList(),
    ): Int {
        val key = normalize(name)
        val tier = if (key == null) null else TIERS[key]
        if (key == null || tier == null) return refuse(io, theme, UNKNOWN, secrets)

        return when (tier) {
            Tier.READ, Tier.LOCAL_WRITE -> 0
            Tier.EXCHANGE -> exchange(key, io, theme, yesFlag, secrets)
            Tier.PRIVILEGED, Tier.DESTRUCTIVE -> guarded(key, io, theme, yesFlag, secrets)
        }
    }

    /**
     * Token form: the first two tokens are resolved as `"group verb"` when such
     * a verb is registered, otherwise the first token alone. A literal `--yes`
     * token is consumed as the typed consent flag. No token is ever echoed.
     */
    fun consent(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        secrets: Collection<String> = emptyList(),
    ): Int {
        val key = canonicalOf(tokens) ?: return refuse(io, theme, UNKNOWN, secrets)
        return consent(key, io, theme, tokens.any { it == "--yes" }, secrets)
    }

    /** EXCHANGE: typed --yes off a TTY, one affirmative answer on a TTY. */
    private fun exchange(
        key: String,
        io: ReplIo,
        theme: Theme,
        yesFlag: Boolean,
        secrets: Collection<String>,
    ): Int {
        if (!theme.interactive) {
            if (yesFlag) return 0
            io.err(theme.renderSafe(Tone.WARN, NEED_TYPED_YES, secrets))
            return 2
        }
        return if (asked(io, theme, secrets)) 0 else declined(io, theme, secrets)
    }

    /** PRIVILEGED/DESTRUCTIVE: a TTY is mandatory; `panic send` is the exception. */
    private fun guarded(
        key: String,
        io: ReplIo,
        theme: Theme,
        yesFlag: Boolean,
        secrets: Collection<String>,
    ): Int {
        if (!theme.interactive) {
            if (yesFlag && key in TYPED_YES_OVERRIDE) return 0
            io.err(theme.renderSafe(Tone.WARN, NEED_TTY, secrets))
            return 2
        }
        // On a TTY the typed flag never substitutes for the visible answer.
        return if (asked(io, theme, secrets)) 0 else declined(io, theme, secrets)
    }

    /** One fresh prompt and one answer; EOF and anything but y/yes refuse. */
    private fun asked(io: ReplIo, theme: Theme, secrets: Collection<String>): Boolean {
        io.out(theme.renderSafe(Tone.LABEL, QUESTION, secrets))
        val answer = io.readLine()?.trim()?.lowercase(Locale.ROOT)
        return answer == "y" || answer == "yes"
    }

    private fun declined(io: ReplIo, theme: Theme, secrets: Collection<String>): Int {
        io.out(theme.renderSafe(Tone.WARN, DECLINED, secrets))
        return 2
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String, secrets: Collection<String>): Int {
        io.err(theme.renderSafe(Tone.WARN, body, secrets))
        return 2
    }

    /** Lowercase, separators to spaces, whitespace collapsed, size bounded. */
    private fun normalize(raw: String): String? {
        val flat = raw.trim().lowercase(Locale.ROOT).replace('.', ' ').replace('-', ' ')
        if (flat.isEmpty() || flat.length > MAX_NAME_CHARS) return null
        val collapsed = flat.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        return collapsed.takeIf { it.isNotEmpty() }
    }

    /** Resolve a token list to a registered canonical name, fail-closed. */
    private fun canonicalOf(tokens: List<String>): String? {
        val first = tokens.firstOrNull()?.let(::normalize) ?: return null
        if (tokens.size > 1) {
            val second = normalize(tokens[1])
            if (second != null) {
                val pair = "$first $second"
                if (pair in TIERS) return pair
            }
        }
        return first.takeIf { it in TIERS }
    }
}
