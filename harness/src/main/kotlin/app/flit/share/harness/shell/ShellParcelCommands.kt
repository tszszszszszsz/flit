package app.flit.share.harness.shell

import java.util.Locale

/**
 * The two offline QR-parcel commands exposed by the interactive shell.
 *
 * This is a pure routing and presentation layer over the injected [call] seam:
 * it builds one canonical argv for the existing one-shot `flit-cli parcel`
 * adapter and returns that seam's result. It never opens a socket, never
 * creates, pre-creates or deletes a directory, never copies, moves or opens a
 * file, never sends, downloads or starts a job, and never calls `exitProcess`.
 *
 * The camera handoff is **copy-only instructions**: [CAMERA_COPY_INSTRUCTION]
 * and [FRAME_COPY_INSTRUCTION] describe the operator's physical copy and are
 * never performed here, so the original on the camera is left untouched. A
 * `--dir` value is passed through as a plain argv value; the shell never
 * pre-creates it, so an absent frame directory is a refusal from the one-shot
 * seam rather than a directory silently manufactured by the shell.
 *
 * Both verbs are LOCAL_WRITE in the closed consent table: each produces local
 * frames or a local output file through the seam and neither exchanges bytes
 * with a peer, so no confirmation prompt is needed. There is no auto-action of
 * any kind after the seam returns -- no send, no open, no download.
 *
 * No caller token, file path, fingerprint, certificate, URI or failure text is
 * echoed: every refusal and status body is a fixed literal. Under [Theme.PLAIN]
 * no ESC byte is emitted and no full 64-hex fingerprint is rendered.
 */
object ShellParcelCommands {

    private const val GROUP = "Carry"
    private const val CLI = "parcel"
    private const val MAX_VALUE = 4096

    /** Closed flag sets; the order is also the canonical argv order. */
    private val ENCODE_FLAGS = listOf("--dir", "--to", "--cert")
    private val DECODE_FLAGS = listOf("--dir", "--out")
    private val VERBS = setOf("encode", "decode")

    // Fixed refusals: no caller token, file path, fingerprint, URI, version,
    // tag, slogan or terminal escape byte. A rejected token is dropped, never
    // echoed.
    private const val UNKNOWN_COMMAND = "unknown parcel command"
    private const val BAD_OPTION = "invalid parcel option"
    private const val BAD_VALUE = "invalid parcel value"
    private const val NO_FILE = "parcel encode needs a file"
    private const val NO_DIR = "frame directory required"
    private const val NO_TO = "recipient fingerprint required"
    private const val NO_CERT = "recipient certificate required"
    private const val NO_OUT = "output path required"
    private const val DONE = "parcel command finished"
    private const val FAILED = "parcel command failed"

    /**
     * Bounded, instruction-only copy guidance. No path, pin or token is
     * interpolated: the operator owns the physical handoff.
     */
    private const val CAMERA_COPY_INSTRUCTION =
        "camera handoff is copy-only: copy the file to the staging folder yourself; do not move or delete the original"
    private const val FRAME_COPY_INSTRUCTION =
        "frame handoff is copy-only: copy the captured frames yourself; do not move or delete the originals"
    private const val BOUNDARY =
        "no auto-send, no auto-open and no download; the operator controls the air gap"

    /** The exact parcel surface, in registration order. No aliases. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "encode",
            group = GROUP,
            helpLine = "seal one file as numbered QR frames",
            detail = "Requires a file plus --dir, --to and --cert. Builds the one-shot parcel encode argv only. The camera handoff is a copy-only operator step; the frame directory is never pre-created and no file is sent or opened here.",
        ),
        CommandSpec(
            name = "decode",
            group = GROUP,
            helpLine = "open one directory of captured QR frames",
            detail = "Requires --dir and --out. Builds the one-shot parcel decode argv only. Frame capture is a copy-only operator step; nothing is auto-opened, sent or downloaded, and no directory is pre-created.",
        ),
    )

    /**
     * Route one already-tokenised command. Accepts either `parcel <verb> ...`
     * or a bare `<verb> ...`; both produce the same canonical argv for [call].
     * Returns [call]'s result on a completed command, 1 when the seam throws,
     * and 2 on any refusal (unknown verb, malformed option, missing value or a
     * stray positional). The seam is reached only after all checks pass.
     */
    fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        call: (List<String>) -> Int,
    ): Int = when (val parsed = parse(tokens)) {
        is ParseResult.Bad -> refuse(io, theme, parsed.reason.body)
        is ParseResult.Ok -> {
            val result = try {
                call(parsed.argv)
            } catch (failure: Exception) {
                // Never relay a failure message: it may carry a path, a URI or
                // a code. No retry, send, open or download follows a failure.
                emit(io, theme, Tone.ERROR, FAILED)
                return 1
            }
            if (result == 0) {
                emit(io, theme, Tone.SUCCESS, DONE)
                emit(
                    io, theme, Tone.MUTED,
                    if (parsed.verb == "encode") CAMERA_COPY_INSTRUCTION else FRAME_COPY_INSTRUCTION,
                )
                emit(io, theme, Tone.MUTED, BOUNDARY)
            } else {
                emit(io, theme, Tone.ERROR, FAILED)
            }
            result
        }
    }

    /** Canonical argv for an encode, or null when the tokens are refused. */
    internal fun encodeArgv(tokens: List<String>): List<String>? = argvOf(tokens, "encode")

    /** Canonical argv for a decode, or null when the tokens are refused. */
    internal fun decodeArgv(tokens: List<String>): List<String>? = argvOf(tokens, "decode")

    private fun argvOf(tokens: List<String>, verb: String): List<String>? =
        when (val parsed = parse(tokens)) {
            is ParseResult.Ok -> parsed.argv.takeIf { parsed.verb == verb }
            is ParseResult.Bad -> null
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
     * and never forwarded, and stray positionals are refused. A single file is
     * the only positional the encode verb accepts.
     */
    private fun parse(tokens: List<String>): ParseResult {
        val (verb, from) = canonicalVerb(tokens) ?: return ParseResult.Bad(Refusal.UNKNOWN)
        if (verb !in VERBS) return ParseResult.Bad(Refusal.UNKNOWN)
        val flags = if (verb == "encode") ENCODE_FLAGS else DECODE_FLAGS
        val values = LinkedHashMap<String, String>()
        var file: String? = null
        var i = from
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token in flags -> {
                    val value = tokens.getOrNull(i + 1) ?: return ParseResult.Bad(Refusal.BAD_OPTION)
                    if (!valid(value)) return ParseResult.Bad(Refusal.BAD_VALUE)
                    if (!values.containsKey(token)) values[token] = value
                    i++ // consume the value; it is not an option token
                }
                token.startsWith("--") && token.contains('=') -> {
                    val name = token.substringBefore('=')
                    if (name in flags) {
                        val value = token.substringAfter('=')
                        if (!valid(value)) return ParseResult.Bad(Refusal.BAD_VALUE)
                        if (!values.containsKey(name)) values[name] = value
                    } // unrecognised name: ignored, never echoed or forwarded
                }
                token.startsWith("--") -> Unit // unknown flag: ignored, never forwarded
                verb == "encode" && file == null -> {
                    if (!valid(token)) return ParseResult.Bad(Refusal.BAD_VALUE)
                    file = token
                }
                else -> return ParseResult.Bad(Refusal.BAD_OPTION) // stray positional
            }
            i++
        }

        if (verb == "encode") {
            val payload = file ?: return ParseResult.Bad(Refusal.NO_FILE)
            if (values["--dir"] == null) return ParseResult.Bad(Refusal.NO_DIR)
            if (values["--to"] == null) return ParseResult.Bad(Refusal.NO_TO)
            if (values["--cert"] == null) return ParseResult.Bad(Refusal.NO_CERT)
            return ParseResult.Ok(
                verb,
                buildList {
                    add(CLI)
                    add(verb)
                    add(payload)
                    for (flag in ENCODE_FLAGS) {
                        val value = values[flag] ?: continue
                        add(flag)
                        add(value)
                    }
                },
            )
        }
        if (values["--dir"] == null) return ParseResult.Bad(Refusal.NO_DIR)
        if (values["--out"] == null) return ParseResult.Bad(Refusal.NO_OUT)
        return ParseResult.Ok(
            verb,
            buildList {
                add(CLI)
                add(verb)
                for (flag in DECODE_FLAGS) {
                    val value = values[flag] ?: continue
                    add(flag)
                    add(value)
                }
            },
        )
    }

    /** Bounded, control-free, non-blank text. Never echoed by any sink. */
    private fun valid(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_VALUE && !value.any { it.isISOControl() }

    /** Scrub first, then style, so no caller data can inject a control sequence. */
    private fun emit(io: ReplIo, theme: Theme, tone: Tone, text: String) {
        io.out(theme.renderSafe(tone, text, emptySet()))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.renderSafe(Tone.WARN, body, emptySet()))
        return 2
    }

    private enum class Refusal(val body: String) {
        UNKNOWN(ShellParcelCommands.UNKNOWN_COMMAND),
        BAD_OPTION(ShellParcelCommands.BAD_OPTION),
        BAD_VALUE(ShellParcelCommands.BAD_VALUE),
        NO_FILE(ShellParcelCommands.NO_FILE),
        NO_DIR(ShellParcelCommands.NO_DIR),
        NO_TO(ShellParcelCommands.NO_TO),
        NO_CERT(ShellParcelCommands.NO_CERT),
        NO_OUT(ShellParcelCommands.NO_OUT),
    }

    private sealed interface ParseResult {
        data class Ok(val verb: String, val argv: List<String>) : ParseResult
        data class Bad(val reason: Refusal) : ParseResult
    }
}
