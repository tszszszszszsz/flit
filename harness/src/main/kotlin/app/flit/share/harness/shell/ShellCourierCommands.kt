package app.flit.share.harness.shell

import java.util.Locale

/**
 * The five courier commands exposed by the interactive shell.
 *
 * This is a pure routing layer over the injected [call] seam: it builds one
 * canonical argv for the existing one-shot courier CLI and returns that seam's
 * result. It never opens a socket, enumerates a bag, copies or moves a bag
 * file, posts a parcel, confirms a delivery or starts a daemon. Bag copy stays
 * an operator step, described by [BAG_COPY_INSTRUCTION] and never performed
 * here. Verbs outside the closed set below are fixed refusals and are never
 * forwarded to the seam.
 *
 * `receive` is an EXCHANGE-tier action and `sweep` is DESTRUCTIVE, so each
 * requires explicit consent on every invocation. Off a terminal only `receive`
 * accepts a typed `--yes`; `sweep` requires a real terminal answer. On a
 * terminal both require an affirmative answer. Consent is never cached. All
 * other verbs are themselves the explicit operator action.
 *
 * No caller token, fingerprint, certificate, URI or failure text is echoed:
 * every refusal and status body is a fixed literal. Under [Theme.PLAIN] no ESC
 * byte is emitted and no full 64-hex fingerprint is rendered.
 */
object ShellCourierCommands {

    private const val GROUP = "Carry"
    private const val CLI = "courier"
    private const val YES = "--yes"
    private const val MAX_VALUE = 4096

    /** Closed flag set; the order is also the canonical argv order. */
    private val FLAG_ORDER = listOf("--to", "--text", "--file", "--circle", "--cert", "--ttl", "--bag")
    private val VALUE_FLAGS = FLAG_ORDER.toSet()
    private val VERBS = setOf("drop", "carry", "receive", "status", "sweep")

    // Fixed refusals: no caller token, fingerprint, URI, version, slogan or
    // terminal escape byte. A rejected token is dropped, never echoed.
    private const val UNKNOWN_COMMAND = "unknown courier command"
    private const val BAD_OPTION = "invalid courier option"
    private const val BAD_VALUE = "invalid courier value"
    private const val BAD_DROP = "courier drop needs --to and one of --text or --file"
    private const val RECEIVE_DECLINED = "cancelled; nothing received"
    private const val RECEIVE_REQUIRED = "confirmation required; nothing received"
    private const val SWEEP_DECLINED = "cancelled; nothing swept"
    private const val SWEEP_REQUIRED = "interactive confirmation required; nothing swept"
    private const val RECEIVE_QUESTION = "open parcels addressed to this identity?"
    private const val SWEEP_QUESTION = "delete expired parcels?"
    private const val DONE = "courier command finished"
    private const val FAILED = "courier command failed"

    /** One bounded instruction line; it is never an action performed by the shell. */
    private const val BAG_COPY_INSTRUCTION =
        "bag copy is an operator step; copy the bag to the courier device yourself. This shell never moves bag files."

    /** The exact courier surface, in registration order. No aliases. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "drop",
            group = GROUP,
            helpLine = "seal a local parcel for one recipient",
            detail = "Requires --to plus --text or --file; --circle, --cert, --ttl and --bag are optional. Bag copy is an operator step; this shell never moves bag files or forwards a parcel.",
        ),
        CommandSpec(
            name = "carry",
            group = GROUP,
            helpLine = "verify the local bag and mark rows carried",
            detail = "Verifies bag rows without posting or confirming anything. Bag copy is an operator step; no parcel leaves this shell.",
        ),
        CommandSpec(
            name = "receive",
            group = GROUP,
            helpLine = "open parcels addressed to this identity",
            detail = "Opens and folds verified parcels. Needs explicit consent on every invocation; a refusal opens nothing. State changes stay local to the one-shot seam.",
        ),
        CommandSpec(
            name = "status",
            group = GROUP,
            helpLine = "show local courier rows",
            detail = "Read-only view of the local ledger. Opens no parcel and changes no state.",
        ),
        CommandSpec(
            name = "sweep",
            group = GROUP,
            helpLine = "drop expired parcels and enforce the bag quota",
            detail = "Deletes expired parcels and enforces the bag quota. Needs explicit consent on every invocation; a refusal deletes nothing.",
        ),
    )

    /**
     * Route one already-tokenised command. Accepts either `courier <verb> ...`
     * or a bare `<verb> ...`; both produce the same canonical argv for [call].
     * Returns [call]'s result on a completed command, 1 when the seam throws,
     * and 2 on any refusal (unknown/unsupported verb, malformed option,
     * missing consent or EOF). The seam is reached only after all checks pass.
     */
    fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        call: (List<String>) -> Int,
    ): Int {
        val verb = canonicalVerb(tokens) ?: return refuse(io, theme, UNKNOWN_COMMAND)
        if (verb.first !in VERBS) return refuse(io, theme, UNKNOWN_COMMAND)
        val options = parse(tokens, verb.second) ?: return refuse(io, theme, BAD_OPTION)
        if (!options.values.values.all(::valid)) {
            return refuse(io, theme, BAD_VALUE)
        }
        if (verb.first == "drop") {
            val to = options.values["--to"]
            val text = options.values["--text"]
            val file = options.values["--file"]
            if (to == null || (text == null) == (file == null)) {
                return refuse(io, theme, BAD_DROP)
            }
        }
        if (verb.first == "receive" && !consent(
            io, theme, options.yes, RECEIVE_QUESTION, RECEIVE_DECLINED, RECEIVE_REQUIRED,
            typedYesAllowed = true,
        )) return 2
        // Sweep deletes parcels: a destructive tier never accepts typed --yes
        // off a terminal. Only an affirmative answer on a TTY can authorise it.
        if (verb.first == "sweep" && !consent(
            io, theme, options.yes, SWEEP_QUESTION, SWEEP_DECLINED, SWEEP_REQUIRED,
            typedYesAllowed = false,
        )) return 2

        val argv = buildList {
            add(CLI)
            add(verb.first)
            for (flag in FLAG_ORDER) {
                val value = options.values[flag] ?: continue
                add(flag)
                add(value)
            }
        }
        val result = try {
            call(argv)
        } catch (failure: Exception) {
            // Never relay a failure message: it may carry a path, a URI or a code.
            emit(io, theme, Tone.ERROR, FAILED)
            return 1
        }
        if (result == 0) {
            emit(io, theme, Tone.SUCCESS, DONE)
            if (verb.first == "drop" || verb.first == "carry") {
                emit(io, theme, Tone.MUTED, BAG_COPY_INSTRUCTION)
            }
        } else {
            emit(io, theme, Tone.ERROR, FAILED)
        }
        return result
    }

    /**
     * Resolve the verb and the index of its first option. A leading group token
     * is accepted once, so the integrator can dispatch on either token shape.
     */
    private fun canonicalVerb(tokens: List<String>): Pair<String, Int>? {
        val first = tokens.firstOrNull()?.lowercase(Locale.ROOT) ?: return null
        if (first == CLI) {
            val second = tokens.getOrNull(1)?.lowercase(Locale.ROOT) ?: return null
            return second to 2
        }
        return first to 1
    }

    /**
     * Tokenise options without echoing a rejected token. A value flag consumes
     * the next token; `--flag=value` is accepted too. Unknown flags are ignored
     * and stray positionals are refused. Duplicate flags keep the first value.
     */
    private fun parse(tokens: List<String>, from: Int): Options? {
        val values = LinkedHashMap<String, String>()
        var yes = false
        var i = from
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token == YES -> yes = true
                token in VALUE_FLAGS -> {
                    val value = tokens.getOrNull(i + 1) ?: return null
                    if (!values.containsKey(token)) values[token] = value
                    i++ // consume the value; it is not an option token
                }
                token.startsWith("--") && token.contains('=') -> {
                    val name = token.substringBefore('=')
                    val value = token.substringAfter('=')
                    if (name in VALUE_FLAGS && !values.containsKey(name)) values[name] = value
                    // Unrecognised name: ignored, never echoed.
                }
                token.startsWith("--") -> Unit // unknown flag: ignored
                else -> return null // stray positional
            }
            i++
        }
        return Options(values, yes)
    }

    /** Bounded, non-blank, control-free text. Values are never echoed to a sink. */
    private fun valid(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_VALUE && !value.any { it.isISOControl() }

    /**
     * One consent choke point for the two state-changing verbs. EXCHANGE
     * accepts a typed `--yes` off a terminal; DESTRUCTIVE never does, because a
     * pipe cannot give the explicit answer that deleting parcels requires.
     */
    private fun consent(
        io: ReplIo,
        theme: Theme,
        yesFlag: Boolean,
        question: String,
        declinedBody: String,
        requiredBody: String,
        typedYesAllowed: Boolean,
    ): Boolean {
        if (!theme.interactive) {
            // A pipe can only give typed consent for the EXCHANGE tier.
            if (typedYesAllowed && yesFlag) return true
            emit(io, theme, Tone.WARN, requiredBody)
            return false
        }
        emit(io, theme, Tone.LABEL, "$question [y/N]")
        val answer = io.readLine()?.trim()?.lowercase(Locale.ROOT)
        if (answer == "y" || answer == "yes") return true
        emit(io, theme, Tone.WARN, declinedBody)
        return false
    }

    /** Scrub first, then style, so no caller data can inject a control sequence. */
    private fun emit(io: ReplIo, theme: Theme, tone: Tone, text: String) {
        io.out(theme.renderSafe(tone, text, emptySet()))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.renderSafe(Tone.WARN, body, emptySet()))
        return 2
    }

    private data class Options(val values: Map<String, String>, val yes: Boolean)
}
