package app.flit.share.harness.shell

import app.flit.share.protocol.client.TransferException
import app.flit.share.protocol.client.TransferUnreachable

/**
 * The status the shell may honestly attach to one observed transfer outcome.
 *
 * These are observations, not claims about a peer's disk:
 *  - [ACCEPTED] means the peer answered with success — "accepted", never
 *    "delivered" (see the interactive-CLI vocabulary decisions);
 *  - [DECLINED] means the peer spoke and said no — the story is over;
 *  - [OWED] means the carrier died with no receiver answer — still owed, and
 *    retriable later; this is explicitly *not* a failure;
 *  - [TRANSIENT] means a prepare status the caller may retry (409/5xx);
 *  - [UNKNOWN] is the fail-closed label for anything else.
 */
enum class TransferStatus {
    ACCEPTED,
    DECLINED,
    OWED,
    TRANSIENT,
    UNKNOWN,
}

/**
 * One outcome the shell actually observed, plus a display-safe label. The label
 * is scrubbed with [ShellRedact] before it reaches a sink, so an observed file
 * name can never smuggle a token, a full pin or a terminal control byte here.
 */
data class TransferObservation(
    val label: String,
    val status: TransferStatus,
)

/**
 * Pure status view for transfer and resume vocabulary.
 *
 * Every entry point reads only its arguments and writes only through the injected
 * `out` sink. No clock, environment, socket, session mutation or job is touched,
 * and no `exitProcess` call exists here.
 *
 * Honest-boundary rules this view enforces on every render:
 *  - the shell exposes **no remote part list**. The receiver keeps its own token-
 *    keyed parts and sidecars, but the shell reports only what it observed, so it
 *    never claims a remote inventory (and never claims none exists either);
 *  - `get` is **non-resumable**: an interrupted download is removed and retried
 *    from the start;
 *  - `TransferUnreachable` is **owed**, not failed; `TransferException` is
 *    **transient**;
 *  - no secret, version string, full 64-hex pin or ESC byte reaches a PLAIN sink.
 */
object ResumeStatusView {

    private const val MAX_OBSERVATIONS = 32
    private const val MAX_LABEL = 64
    private const val UNKNOWN = "?"

    /** A version claim smuggled into an observed label is replaced, never shown. */
    private val VERSION_CLAIM = Regex(
        """\b(?:version|ver|v)[-_\s]*\d+(?:\.\d+){1,3}\b|(?<![\d.])\d+\.\d+\.\d+(?![\d.])""",
        RegexOption.IGNORE_CASE,
    )

    /** A ticket URI carries a bearer value in its `t=` field; mask the whole span. */
    private val TICKET_URI = Regex("""\b[A-Za-z][A-Za-z0-9+.-]*://[^\s]*""")

    /** Remnant of an ESC CSI/SGR sequence whose ESC byte was stripped earlier. */
    private val SGR_REMNANT = Regex("""\[[0-9;?]*[A-Za-z]""")

    /**
     * Classify one observed failure. The exception *message and status value are
     * never rendered*: the type alone decides the status, so a hostile detail
     * cannot leak a token or a version through this path.
     */
    fun statusOf(failure: Throwable): TransferStatus = when (failure) {
        is TransferUnreachable -> TransferStatus.OWED
        is TransferException -> TransferStatus.TRANSIENT
        else -> TransferStatus.UNKNOWN
    }

    /**
     * Render a bounded transfer-status view: a heading, one line per observed
     * outcome (1-based), then the fixed honest-boundary lines. Everything except
     * the caller's labels is a fixed string; labels are scrubbed before styling.
     */
    fun render(
        observations: List<TransferObservation>,
        theme: Theme,
        secrets: Collection<String> = emptyList(),
        out: (String) -> Unit,
    ) {
        out(theme.render(Tone.HEADING, "Transfer status"))
        val shown = observations.take(MAX_OBSERVATIONS)
        shown.forEachIndexed { index, observation ->
            val number = theme.render(Tone.LABEL, "${index + 1}.")
            val label = theme.render(Tone.VALUE, safeLabel(observation.label, secrets))
            val note = theme.render(Tone.MUTED, noteOf(observation.status))
            out("  $number $label: $note")
        }
        if (observations.size > MAX_OBSERVATIONS) {
            // Fixed body: never echo a label from the truncated tail.
            out(theme.render(Tone.MUTED, "  ... ${observations.size - MAX_OBSERVATIONS} more (not shown)."))
        }
        boundary(theme, out)
    }

    /**
     * The fixed vocabulary lines. Kept separate so a `status` command can show
     * them without any observed outcomes. They make no claim about a remote part
     * inventory and state that `get` is non-resumable.
     */
    fun boundary(theme: Theme, out: (String) -> Unit) {
        out(theme.render(Tone.MUTED, "No remote part list is exposed by this shell."))
        out(
            theme.render(
                Tone.MUTED,
                "get is non-resumable: an interrupted download is removed and restarted from the start.",
            ),
        )
    }

    /** Fixed, safe wording for one status; no caller data is interpolated. */
    private fun noteOf(status: TransferStatus): String = when (status) {
        TransferStatus.ACCEPTED -> "accepted (transfer concluded)"
        TransferStatus.DECLINED -> "declined (peer refused)"
        TransferStatus.OWED -> "owed (no receiver answer; retry later, not a failure)"
        TransferStatus.TRANSIENT -> "transient (receiver busy; safe to retry)"
        TransferStatus.UNKNOWN -> "unknown outcome"
    }

    /**
     * Mask registered secrets first, before any other transformation: a secret
     * must never be shortened, rewritten into a different shape or discarded by
     * a later fail-closed step. Structural hazards are then rejected *before*
     * the version rewrite, which inserts its own `?` marker; checking afterwards
     * would mistake that marker for a query separator and throw away the mask.
     * A label whose bearer span was masked fails closed to [ShellRedact.MASK]
     * instead of the bare [UNKNOWN] marker, so the mask reaches the sink.
     */
    private fun safeLabel(raw: String, secrets: Collection<String>): String {
        var text = raw.filter { !it.isISOControl() }
        var masked = false
        secrets.asSequence()
            .map { it.filter { !it.isISOControl() } }
            .filter { it.isNotBlank() && !ShellRedact.MASK.contains(it) }
            .sortedByDescending { it.length }
            .forEach { secret ->
                if (text.contains(secret)) {
                    text = text.replace(secret, ShellRedact.MASK)
                    masked = true
                }
            }

        // A ticket URI is itself a bearer-bearing shape: mask the whole span,
        // not just its `t=` value, so no scheme/query prefix reaches a sink.
        text = TICKET_URI.replace(text) { ShellRedact.MASK }

        if (text.contains("://") || text.contains('/') || text.contains('\\') ||
            text.contains('~') || text.contains('?') || text.contains('&') ||
            text.contains('#') || text.contains(';') ||
            // An ESC-stripped SGR sequence leaves "[31m" behind; that is a
            // terminal-control remnant, not displayable label text.
            SGR_REMNANT.containsMatchIn(text)
        ) return UNKNOWN

        val scrubbed = ShellRedact.scrub(text, emptyList())
        val noVersion = VERSION_CLAIM.replace(scrubbed, UNKNOWN)
        return noVersion.take(MAX_LABEL).ifEmpty { UNKNOWN }
    }
}
