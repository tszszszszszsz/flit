package app.flit.share.harness.shell

import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * The circle surface of the interactive shell: a pure routing and presentation
 * layer over the unchanged one-shot `circle` command.
 *
 * Nothing here opens a socket, mints or writes a key, rotates a group, expands a
 * path or calls `exitProcess`. The single injected [call] seam is the only way a
 * circle action can run, and it is reached only after explicit consent. The
 * seam receives a canonical argv whose first token is always `"circle"`, so the
 * integrator can hand it straight to the existing one-shot runner.
 *
 * Boundaries that matter here:
 * - The registered verbs are exactly create, join, post, poll, vote, file,
 *   receipt, pad, role, kick, leave and sync. `rekey` is a recorded boundary:
 *   there is no spec, no argv form and no branch for it here; rotation is a
 *   host-side event on departure. An unknown verb is refused with one fixed
 *   line, and the submitted token is dropped, never echoed.
 * - Every verb needs consent before the seam is called. The exchange tier
 *   accepts a typed `--yes` off a terminal or one affirmative answer on one;
 *   the privileged/destructive tier (role, kick, leave) requires a real TTY
 *   answer and refuses a piped `--yes`. Consent is never cached.
 * - `--yes` is a shell-local control: it is consumed here and never forwarded
 *   in the canonical argv. A rejected flag, value or pad subverb is never
 *   echoed. No output line carries a secret, a version, a full 64-hex pin or
 *   an ESC byte under a plain theme.
 */
object ShellCircleCommands {

    private const val GROUP = "Circle"
    private const val COMMAND = "circle"
    private const val MAX_VALUE_CHARS = 4096
    private const val MAX_ARGV_TOKENS = 128
    private const val MAX_SECRET_CHARS = 16

    // Fixed refusals. None interpolates user input, a selector, a token, a
    // fingerprint, a version or a control byte.
    private const val UNKNOWN = "unknown circle command"
    private const val BAD_ARGS = "invalid circle arguments"
    private const val NEED_TTY = "this circle action requires an interactive terminal"
    private const val NEED_YES = "confirmation requires --yes in a non-TTY session"
    private const val DECLINED = "cancelled; nothing published"
    private const val FAILED = "circle command failed"
    private const val CONSENT_QUESTION = "publish this circle change? [y/N]"

    /** The exact circle surface, in registration order. No `rekey` spec. */
    private val VERBS = listOf(
        "create", "join", "post", "poll", "vote", "file",
        "receipt", "pad", "role", "kick", "leave", "sync",
    )

    /** Governance and destructive verbs: a terminal answer only, never a piped flag. */
    private val PRIVILEGED = setOf("role", "kick", "leave")

    /** Closed flag allowlist; every other flag refuses without being echoed. */
    private val VALUE_FLAGS = setOf(
        "--circle", "--invite", "--text", "--file", "--target", "--role",
        "--option", "--host", "--host-fp", "--sha", "--drop-id", "--key",
    )

    /** `--option` is repeatable for `poll`; every other single-value flag is not. */
    private val REPEATABLE = setOf("--option")

    /** Only `pad` takes one bare subverb; all other verbs are flag-only. */
    private val PAD_SUBS = setOf("put", "del", "show")

    /** The exact circle surface, in registration order. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "create",
            group = GROUP,
            helpLine = "mint a circle id and invite token",
            detail = "Create local circle state and print the host handoff. Publishes nothing until you confirm.",
        ),
        CommandSpec(
            name = "join",
            group = GROUP,
            helpLine = "join a circle at a host",
            detail = "Fetch the group key from --host, bound to a typed --host-fp anchor. The invite is never echoed.",
        ),
        CommandSpec(
            name = "post",
            group = GROUP,
            helpLine = "publish a signed message or file announcement",
            detail = "With --text publish a message; with --file publish a name/size/digest reference only. Needs confirmation.",
        ),
        CommandSpec(
            name = "poll",
            group = GROUP,
            helpLine = "publish a signed poll",
            detail = "Use --text for the question and repeat --option for each answer. Needs confirmation.",
        ),
        CommandSpec(
            name = "vote",
            group = GROUP,
            helpLine = "change your answer on the latest poll",
            detail = "Use --option N to answer the most recent known poll. Needs confirmation.",
        ),
        CommandSpec(
            name = "file",
            group = GROUP,
            helpLine = "announce a file and send sealed bytes",
            detail = "Publish a keyed reference for --file and deliver sealed bytes to current members with a certificate. Needs confirmation.",
        ),
        CommandSpec(
            name = "receipt",
            group = GROUP,
            helpLine = "sign an acknowledgement for a keyed drop",
            detail = "Use --sha with an optional --drop-id and --host. Publishes provenance fields only; needs confirmation.",
        ),
        CommandSpec(
            name = "pad",
            group = GROUP,
            helpLine = "read or edit the shared line pad",
            detail = "put --key K --text T publishes one signed line; del --key K tombstones it; show reads local lines.",
        ),
        CommandSpec(
            name = "role",
            group = GROUP,
            helpLine = "appoint or remove an admin",
            detail = "Use --target FP with --role ADMIN or MEMBER. Privileged: requires a terminal answer.",
        ),
        CommandSpec(
            name = "kick",
            group = GROUP,
            helpLine = "kick a member from the circle",
            detail = "Use --target FP. Privileged and destructive: requires a terminal answer; key rotation stays host-side.",
        ),
        CommandSpec(
            name = "leave",
            group = GROUP,
            helpLine = "leave the circle and discard the local key",
            detail = "Publish a leave event and drop local state. Privileged and destructive: requires a terminal answer.",
        ),
        CommandSpec(
            name = "sync",
            group = GROUP,
            helpLine = "pull the signed circle log and tally",
            detail = "Fetch the shared log through the typed host fingerprint pin and fold only verified events. Needs confirmation.",
        ),
    )

    /**
     * Route one already-tokenised circle command. Both `post ...` and the
     * explicit `circle post ...` spelling are accepted; the canonical argv sent
     * to [call] always starts with `"circle"`. Returns 0 or the seam's status on
     * success, 2 on a fixed refusal or declined consent, and 1 when the seam
     * throws. Cancellation is never swallowed.
     */
    suspend fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        call: (List<String>) -> Int,
    ): Int {
        val parsed = when (val result = parse(tokens)) {
            is Parsed -> result
            ParseFailure.BadArgs -> return refuse(io, theme, BAD_ARGS)
            ParseFailure.Unknown -> return refuse(io, theme, UNKNOWN)
        }
        val secrets = session.secrets().filter { it.length >= MAX_SECRET_CHARS }
        if (!consent(parsed.verb, parsed.yes, io, theme, secrets)) return 2
        return try {
            call(parsed.argv)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // A failure message may carry a host, an invite or a path. Report a
            // fixed body only; never relay the throwable text.
            emitErr(io, theme, Tone.ERROR, FAILED, secrets)
            1
        }
    }

    /** One parse outcome; no outcome carries a rejected token. */
    private sealed interface ParseResult

    private data class Parsed(val verb: String, val argv: List<String>, val yes: Boolean) : ParseResult

    /** A refusal is either an unknown verb or a bad argument; neither echoes input. */
    private sealed interface ParseFailure : ParseResult {
        data object BadArgs : ParseFailure
        data object Unknown : ParseFailure
    }

    /**
     * Closed lexer over already-tokenised input. It normalises `--flag=value`
     * to a `--flag`, `value` pair, keeps repeats of `--option` in order, makes
     * conflicting single-value flags a refusal, and consumes `--yes` so it is
     * never forwarded. An unknown flag, a bare token outside `pad`, an unsafe
     * value or an over-long argv fails closed. No rejected token is echoed.
     */
    private fun parse(tokens: List<String>): ParseResult {
        var at = 0
        if (tokens.getOrNull(0)?.equals(COMMAND, ignoreCase = true) == true) at = 1
        val verb = tokens.getOrNull(at)?.lowercase(Locale.ROOT)
            ?: return ParseFailure.Unknown
        if (verb !in VERBS) return ParseFailure.Unknown

        val argv = ArrayList<String>(MAX_ARGV_TOKENS).apply { add(COMMAND); add(verb) }
        val single = HashMap<String, String>()
        val options = ArrayList<Pair<String, String>>()
        var yes = false
        var padSub: String? = null
        var i = at + 1
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token == "--yes" -> yes = true
                token.startsWith("--yes=") -> {
                    yes = when (token.substring("--yes=".length).lowercase(Locale.ROOT)) {
                        "true", "1" -> true
                        "false", "0" -> false
                        else -> return ParseFailure.BadArgs
                    }
                }
                token.startsWith("--") -> {
                    val eq = token.indexOf('=')
                    val flag = if (eq < 0) token else token.substring(0, eq)
                    if (flag !in VALUE_FLAGS) return ParseFailure.BadArgs
                    val value: String
                    if (eq >= 0) {
                        value = token.substring(eq + 1)
                    } else {
                        value = tokens.getOrNull(i + 1) ?: return ParseFailure.BadArgs
                        i++ // consume the value; it is never a positional token
                    }
                    if (!safeValue(value, flag)) return ParseFailure.BadArgs
                    if (flag in REPEATABLE) {
                        options.add(flag to value)
                    } else {
                        val previous = single.putIfAbsent(flag, value)
                        if (previous == null) options.add(flag to value)
                        else if (previous != value) return ParseFailure.BadArgs
                    }
                }
                verb == "pad" && padSub == null && token.lowercase(Locale.ROOT) in PAD_SUBS ->
                    padSub = token.lowercase(Locale.ROOT)
                else -> return ParseFailure.BadArgs
            }
            i++
        }
        if (padSub != null) argv.add(padSub)
        options.forEach { (flag, value) ->
            argv.add(flag)
            argv.add(value)
        }
        if (argv.size > MAX_ARGV_TOKENS) return ParseFailure.BadArgs
        return Parsed(verb, argv, yes)
    }

    /** Bounded, control-free value; a pairing URI is a bearer secret, not a flag value. */
    private fun safeValue(raw: String, flag: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_VALUE_CHARS) return false
        if (raw.any { it.isISOControl() }) return false
        if (raw.startsWith("flit://", ignoreCase = true)) return false
        if (flag == "--host-fp" && !is64Hex(raw)) return false
        return true
    }

    private fun is64Hex(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /**
     * One consent decision, never cached. Off a terminal an exchange verb needs
     * a typed `--yes`; a privileged/destructive verb refuses off a terminal
     * even with `--yes`. On a terminal exactly one `y`/`yes` answer grants it.
     */
    private fun consent(
        verb: String,
        yes: Boolean,
        io: ReplIo,
        theme: Theme,
        secrets: Collection<String>,
    ): Boolean {
        if (!theme.interactive) {
            if (verb in PRIVILEGED) {
                emitErr(io, theme, Tone.WARN, NEED_TTY, secrets)
                return false
            }
            if (!yes) {
                emitErr(io, theme, Tone.WARN, NEED_YES, secrets)
                return false
            }
            return true
        }
        emit(io, theme, Tone.LABEL, CONSENT_QUESTION, secrets)
        val answer = try {
            io.readLine()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }?.trim()?.lowercase(Locale.ROOT)
        if (answer == "y" || answer == "yes") return true
        emitErr(io, theme, Tone.WARN, DECLINED, secrets)
        return false
    }

    /** Scrub before styling: no secret or terminal byte reaches either sink. */
    private fun emit(
        io: ReplIo,
        theme: Theme,
        tone: Tone,
        body: String,
        secrets: Collection<String>,
    ) {
        io.out(theme.renderSafe(tone, body, secrets))
    }

    private fun emitErr(
        io: ReplIo,
        theme: Theme,
        tone: Tone,
        body: String,
        secrets: Collection<String>,
    ) {
        io.err(theme.renderSafe(tone, body, secrets))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.render(Tone.WARN, body))
        return 2
    }
}
