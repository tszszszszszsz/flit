package app.flit.share.harness.shell

import app.flit.share.protocol.Protocol
import app.flit.share.protocol.relay.RelayCore
import java.util.Locale

/**
 * A token verdict derived only from the existing [RelayCore] rules. [problem] is
 * null, "missing-token" or "weak-token"; [note] is fixed plain-language guidance
 * and never contains the token. The Shannon estimate is a heuristic, not a
 * security proof.
 */
data class RelayTokenReport(
    val strong: Boolean,
    val problem: String?,
    val note: String,
)

/**
 * The relay surface of the interactive shell: `relay setup` and `relay status`.
 *
 * Boundaries, all fail-closed:
 * - Relay is opt-in and last. Direct Wi-Fi/LAN routes come first; no relay is
 *   discovered, announced or dialed by this file.
 * - `setup` is instruction-only. It prints a bounded, fixed instruction and
 *   starts no listener, subscription or background job. The injected [call]
 *   seam is deliberately never invoked in this slice: routing to the one-shot
 *   relay command would start a daemon, which this slice does not own.
 * - The harness send path has no `relayFor` wiring, so neither subcommand may
 *   claim a reachable send route. Both state that boundary explicitly.
 * - Token strength is judged only by [RelayCore.isStrongToken] and
 *   [RelayCore.bindTokenProblem]. A non-loopback bind with a missing or weak
 *   token is refused before any instruction or call; loopback keeps the local
 *   development path. The token value is never echoed, logged or persisted.
 * - No `exitProcess`, no `:app` import, no secret, version, tag, full 64-hex
 *   pin or ESC byte in any sink. Every dynamic string passes the redaction
 *   choke point before it reaches an output sink.
 */
object ShellRelayCommands {

    private const val GROUP = "Operator"
    private const val DEFAULT_HOST = "127.0.0.1"
    private const val DEFAULT_PORT = Protocol.DEFAULT_PORT + 1
    private const val MAX_HOST_CHARS = 253

    // Fixed refusals: none carries a caller token, address, fingerprint, URI,
    // version or slogan. A rejected option is dropped, never echoed.
    private const val UNKNOWN_SUB = "usage: relay setup | status"
    private const val BAD_OPTION = "invalid relay option"
    private const val NO_TOKEN = "no token set for a non-loopback relay bind"
    private const val WEAK_TOKEN = "token too weak for a non-loopback relay bind"

    private const val STRONG_NOTE = "strong token: at least 12 characters and 48 estimated bits"
    private const val MISSING_NOTE = "no token set; a non-loopback bind needs a strong token"
    private const val WEAK_NOTE = "weak token: at least 12 characters and 48 estimated bits are needed for a non-loopback bind"

    private const val OPT_IN_LAST = "relay is opt-in and last; direct Wi-Fi and LAN routes come first"
    private const val NO_ROUTE = "the harness send path has no relay route; this shell does not dial relays"

    private val SETUP_LINES = listOf(
        "relay setup is guidance only: no listener starts and no peer is dialed",
        "self-host a blind relay with the separate one-shot relay command",
        "a relay pairs by fingerprint and copies opaque bytes; it has no directory",
        OPT_IN_LAST,
        NO_ROUTE,
        "a strong token needs at least 12 characters and 48 estimated bits",
        "non-loopback binds need that token; loopback allows local tests",
    )

    private val STATUS_LINES = listOf(
        "relay status",
        OPT_IN_LAST,
        "this shell starts no relay daemon and dials no relay",
        NO_ROUTE,
        "no relay token is held or shown by this slice",
    )

    /** The exact relay surface, in registration order. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "relay",
            group = GROUP,
            helpLine = "show relay setup guidance or status",
            detail = "relay setup [--host IP] [--port P] [--token T] prints bounded guidance only; it starts no listener and dials no peer. A non-loopback bind needs a strong token. relay status shows the opt-in boundary. Relay is last: the harness send path has no relay route.",
        ),
    )

    /**
     * Pure token verdict over the existing relay rules. Missing and weak values
     * are both reported as not strong; no input throws and nothing is printed.
     */
    fun tokenReport(token: String?): RelayTokenReport {
        val problem = RelayCore.bindTokenProblem(token, loopback = false)
        val note = when (problem) {
            null -> STRONG_NOTE
            "missing-token" -> MISSING_NOTE
            else -> WEAK_NOTE
        }
        return RelayTokenReport(
            strong = RelayCore.isStrongToken(token),
            problem = problem,
            note = note,
        )
    }

    /**
     * Route one already-tokenised `relay` line. Returns 0 on success and 2 on
     * any refusal. [call] is injected for seam parity with the other W4 command
     * groups but is intentionally unused: there is no daemon start, no dial and
     * no route claim in this slice. The token and every rejected value stay out
     * of all output.
     */
    @Suppress("UNUSED_PARAMETER")
    fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        call: (List<String>) -> Int,
    ): Int {
        val head = tokens.firstOrNull()?.lowercase(Locale.ROOT)
        if (head != "relay") return refuse(io, theme, UNKNOWN_SUB)
        return when (tokens.getOrNull(1)?.lowercase(Locale.ROOT)) {
            "setup" -> setup(tokens, io, theme)
            "status" -> status(io, theme)
            else -> refuse(io, theme, UNKNOWN_SUB)
        }
    }

    private fun status(io: ReplIo, theme: Theme): Int {
        STATUS_LINES.forEach { io.out(theme.render(Tone.VALUE, it)) }
        return 0
    }

    private fun setup(tokens: List<String>, io: ReplIo, theme: Theme): Int {
        val args = parseSetup(tokens) ?: return refuse(io, theme, BAD_OPTION)
        if (!isLoopback(args.host)) {
            // Fail closed: any problem other than a known safe value is treated
            // as a weak token, and no instruction is printed for it.
            val problem = RelayCore.bindTokenProblem(args.token, loopback = false)
            if (problem != null) {
                return refuse(
                    io, theme,
                    if (problem == "missing-token") NO_TOKEN else WEAK_TOKEN,
                )
            }
        }
        // The token is a local secret; registering it keeps it out of every
        // line even if a caller supplies a host value that equals it.
        val secrets = listOfNotNull(args.token?.takeIf { it.isNotBlank() })
        SETUP_LINES.forEach { say(io, theme, Tone.VALUE, it, secrets) }
        say(io, theme, Tone.LABEL, "example bind: ${args.host}:${args.port}", secrets)
        return 0
    }

    private data class SetupArgs(val host: String, val port: Int, val token: String?)

    /**
     * Parse `--host`, `--port` and `--token` in both `--flag value` and
     * `--flag=value` forms. Every occurrence must be valid; a malformed
     * trailing flag is not masked by an earlier valid one. Absence means the
     * loopback default, the next port after the protocol default, and no token.
     */
    private fun parseSetup(tokens: List<String>): SetupArgs? {
        var host = DEFAULT_HOST
        var port = DEFAULT_PORT
        var token: String? = null
        var i = 2
        while (i < tokens.size) {
            val flag = tokens[i]
            when {
                flag == "--host" -> {
                    host = tokens.getOrNull(i + 1) ?: return null
                    i += 2
                }
                flag.startsWith("--host=") -> {
                    host = flag.substring("--host=".length)
                    i++
                }
                flag == "--port" -> {
                    port = tokens.getOrNull(i + 1)?.toIntOrNull() ?: return null
                    i += 2
                }
                flag.startsWith("--port=") -> {
                    port = flag.substring("--port=".length).toIntOrNull() ?: return null
                    i++
                }
                flag == "--token" -> {
                    token = tokens.getOrNull(i + 1) ?: return null
                    i += 2
                }
                flag.startsWith("--token=") -> {
                    token = flag.substring("--token=".length)
                    i++
                }
                else -> return null
            }
        }
        if (!validHost(host) || port !in 1..65_535) return null
        return SetupArgs(host = host, port = port, token = token)
    }

    /** Literal-only host check: no DNS lookup, no whitespace, no control byte. */
    private fun validHost(host: String): Boolean {
        if (host.isEmpty() || host.length > MAX_HOST_CHARS) return false
        if (host.any { it.isWhitespace() || it.isISOControl() }) return false
        return host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-:[]" }
    }

    /**
     * Literal loopback forms only; a wildcard bind or a hostname that merely
     * starts with "127." is deliberately not one, so a DNS name cannot bypass
     * the strong-token rule. No resolution or other network I/O happens here.
     */
    private fun isLoopback(host: String): Boolean {
        val value = host.lowercase(Locale.ROOT)
        if (value == "localhost" || value == "::1" || value == "[::1]" ||
            value == "0:0:0:0:0:0:0:1"
        ) return true
        val parts = value.split('.')
        if (parts.size != 4 || parts[0] != "127") return false
        return parts.drop(1).all { part ->
            part.length in 1..3 && part.all { ch -> ch in '0'..'9' } &&
                (part.toIntOrNull()?.let { it in 0..255 } == true)
        }
    }

    private fun say(
        io: ReplIo,
        theme: Theme,
        tone: Tone,
        text: String,
        secrets: Collection<String>,
    ) {
        io.out(theme.renderSafe(tone, text, secrets))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.render(Tone.WARN, body))
        return 2
    }
}
