package app.flit.share.harness.shell

import app.flit.share.DownloadCode
import java.util.Locale

/**
 * The shell's `host` and `ticket` commands.
 *
 * This layer parses, validates and gates; it never opens a socket, expands a
 * path or prints a bearer value. Four injected seams carry every effect:
 * [startHost] runs a bounded host helper, [hostStatus] and [stopHost] observe
 * and end it, and [useTicket] hands a canonical one-shot argv to the child JVM.
 *
 * A host ticket contains the bearer token and the full fingerprint. It is
 * handed to the operator exactly once, only on an interactive terminal; every
 * other line goes through the redaction choke point before a sink sees it.
 */
object ShellDownloadFlow {

    private const val GROUP = "Download"
    private const val MAX_VALUE = 4096
    private const val MAX_CODE = 2048

    private const val UNKNOWN = "unknown download command"
    private const val DEFAULT_DEST = "flit-downloads"
    private const val BAD_OPTION = "invalid download option"
    private const val BAD_PORT = "invalid port"
    private const val BAD_DIR = "invalid directory"
    private const val BAD_TICKET = "invalid download ticket"
    private const val BAD_ANCHOR = "invalid TLS anchor"
    private const val HOST_DECLINED = "cancelled; no share started"
    private const val HOST_REQUIRED = "confirmation required; no share started"
    private const val TICKET_DECLINED = "cancelled; nothing requested"
    private const val TICKET_REQUIRED = "confirmation required; nothing requested"
    private const val HOST_STARTED = "share started"
    private const val HOST_STOPPED = "share stopped; child sockets may stay bound until JVM exit"

    /** The exact host/ticket surface, in registration order. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "host",
            group = GROUP,
            helpLine = "start a bounded download share",
            aliases = setOf("share"),
            detail = "Start a download share with --dir PATH and optional --port, --alias, --token, --hidden. Grants download access only when explicitly started, prints the ticket once on a terminal, and records a bounded helper. host status shows the phase; host stop ends the helper. No account, cloud or daemon.",
        ),
        CommandSpec(
            name = "ticket",
            group = GROUP,
            helpLine = "use a pasted download ticket",
            detail = "Read a pasted flit://get ticket through the one-shot list command, or --all through get. A typed --host-fp overrides the TLS anchor. The token is never echoed; requires explicit confirmation before any request leaves this device.",
        ),
    )

    /**
     * Route one host/ticket line. Returns the injected result for a completed
     * action, 0 for status and stop, and 2 on any refusal.
     */
    suspend fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        startHost: (List<String>) -> Int,
        hostStatus: () -> String,
        stopHost: () -> Unit,
        useTicket: (List<String>) -> Int,
    ): Int {
        val command = tokens.firstOrNull()?.lowercase(Locale.ROOT)
        return when (command) {
            "host", "share" -> host(tokens, io, theme, session, startHost, hostStatus, stopHost)
            "ticket" -> ticket(tokens, io, theme, session, useTicket)
            else -> refuse(io, theme, UNKNOWN)
        }
    }

    // ==== host ================================================================

    private fun host(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        startHost: (List<String>) -> Int,
        hostStatus: () -> String,
        stopHost: () -> Unit,
    ): Int {
        val verb = tokens.getOrNull(1)?.lowercase(Locale.ROOT)
        if (verb == "status") {
            emit(io, theme, Tone.VALUE, hostStatus(), emptySet())
            return 0
        }
        if (verb == "stop") {
            stopHost()
            emit(io, theme, Tone.MUTED, HOST_STOPPED, emptySet())
            return 0
        }
        // Any other second token is a flag, not a verb; parse validates it.
        val options = parse(tokens, 1)
        if (options.bad || options.positional.isNotEmpty()) return refuse(io, theme, BAD_OPTION)
        val port = options.values["--port"]
        if (port != null && (port.length > 5 || port.toIntOrNull() !in 1..65535)) {
            return refuse(io, theme, BAD_PORT)
        }
        val dir = options.values["--dir"]
        if (dir != null && !safe(dir)) return refuse(io, theme, BAD_DIR)
        val token = options.values["--token"]
        if (token != null && !safe(token)) return refuse(io, theme, BAD_OPTION)
        val secrets = session.secrets().toSet() + listOfNotNull(token)

        if (!consent(io, theme, options.yes, "start a share that grants downloads?",
                HOST_DECLINED, HOST_REQUIRED, secrets)
        ) return 2

        val argv = ArrayList<String>()
        argv += "host"
        options.values.forEach { (flag, value) -> argv += flag; argv += value }
        if (options.flags.contains("--hidden")) argv += "--hidden"
        val status = try {
            startHost(argv)
        } catch (_: Exception) {
            return 2
        }
        emit(io, theme, if (status == 0) Tone.SUCCESS else Tone.ERROR,
            if (status == 0) HOST_STARTED else "share failed", secrets)
        return status
    }

    // ==== ticket ==============================================================

    private fun ticket(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        useTicket: (List<String>) -> Int,
    ): Int {
        val options = parse(tokens, 1)
        if (options.bad || options.positional.size > 1) return refuse(io, theme, BAD_OPTION)
        val raw = options.positional.firstOrNull() ?: return refuse(io, theme, BAD_TICKET)
        if (raw.length > MAX_CODE || DownloadCode.parse(raw) == null) {
            return refuse(io, theme, BAD_TICKET)
        }
        val anchor = options.values["--host-fp"]
        if (anchor != null && !is64Hex(anchor)) return refuse(io, theme, BAD_ANCHOR)
        val secrets = session.secrets().toSet() + listOf(raw) + listOfNotNull(anchor)

        if (!consent(io, theme, options.yes, "request files from this ticket?",
                TICKET_DECLINED, TICKET_REQUIRED, secrets)
        ) return 2

        val argv = ArrayList<String>()
        argv += if (options.flags.contains("--all")) "get" else "list"
        argv += raw
        if (anchor != null) { argv += "--host-fp"; argv += anchor }
        if (options.flags.contains("--all")) {
            // The one-shot `get` refuses a missing --dest; supply a bounded,
            // caller-visible landing directory so `--all` actually downloads.
            val dest = options.values["--dest"] ?: DEFAULT_DEST
            argv += "--dest"; argv += dest
            argv += "--all"
        }
        return try {
            useTicket(argv)
        } catch (_: Exception) {
            2
        }
    }

    // ==== shared ==============================================================

    private fun consent(
        io: ReplIo,
        theme: Theme,
        yesFlag: Boolean,
        question: String,
        declined: String,
        required: String,
        secrets: Set<String>,
    ): Boolean {
        if (!theme.interactive) {
            if (yesFlag) return true
            emit(io, theme, Tone.WARN, required, secrets)
            return false
        }
        emit(io, theme, Tone.LABEL, "$question [y/N]", secrets)
        val answer = io.readLine()?.trim()?.lowercase(Locale.ROOT)
        if (answer == "y" || answer == "yes") return true
        emit(io, theme, Tone.WARN, declined, secrets)
        return false
    }

    private fun parse(tokens: List<String>, from: Int): Options {
        val positional = ArrayList<String>()
        val values = LinkedHashMap<String, String>()
        val flags = HashSet<String>()
        var yes = false
        var bad = false
        var i = from
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token == "--yes" -> yes = true
                token == "--hidden" || token == "--all" -> flags += token
                token == "--port" || token == "--dir" || token == "--alias" ||
                    token == "--dest" || token == "--token" || token == "--host-fp" -> {
                    val value = tokens.getOrNull(i + 1)
                    if (value.isNullOrEmpty()) bad = true
                    else { values[token] = value; i++ }
                }
                token.startsWith("--") && token.contains('=') -> {
                    val name = token.substringBefore('=')
                    val value = token.substringAfter('=')
                    if (value.isEmpty()) bad = true
                    else if (name == "--port" || name == "--dir" || name == "--alias" ||
                        name == "--dest" || name == "--token" || name == "--host-fp") values[name] = value
                    else bad = true
                }
                token.startsWith("--") -> bad = true
                else -> positional += token
            }
            i++
        }
        return Options(positional, values, flags, yes, bad)
    }

    private data class Options(
        val positional: List<String>,
        val values: Map<String, String>,
        val flags: Set<String>,
        val yes: Boolean,
        val bad: Boolean,
    )

    private fun emit(io: ReplIo, theme: Theme, tone: Tone, text: String, secrets: Set<String>) {
        io.out(theme.renderSafe(tone, text, secrets))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.renderSafe(Tone.WARN, body, emptySet()))
        return 2
    }

    private fun safe(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_VALUE && !value.any { it.isISOControl() }

    private fun is64Hex(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}
