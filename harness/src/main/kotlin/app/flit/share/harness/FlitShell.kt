package app.flit.share.harness

import app.flit.share.harness.shell.CommandRegistry
import app.flit.share.harness.shell.DiscoveryCollector
import app.flit.share.harness.shell.Repl
import app.flit.share.harness.shell.ReplIo
import app.flit.share.harness.shell.Session
import app.flit.share.harness.shell.PeerCache
import app.flit.share.harness.shell.PosixLineEditor
import app.flit.share.harness.shell.runReplGuarded
import app.flit.share.harness.shell.ShellCommands
import app.flit.share.harness.shell.ShellDiscoveryCommands
import app.flit.share.harness.shell.ShellDownloadFlow
import app.flit.share.harness.shell.ShellGetFlow
import app.flit.share.harness.shell.ShellSendFlow
import app.flit.share.harness.shell.ShellHelp
import app.flit.share.harness.shell.ShellHistory
import app.flit.share.harness.shell.ShellPrompt
import app.flit.share.harness.shell.ShellRedact
import app.flit.share.harness.shell.ShellPanicCommands
import app.flit.share.harness.shell.ShellRelayCommands
import app.flit.share.harness.shell.ShellQrCommands
import app.flit.share.harness.shell.ShellTrustCommands
import app.flit.share.harness.shell.ShellParcelCommands
import app.flit.share.harness.shell.ShellCourierCommands
import app.flit.share.harness.shell.ShellCircleCommands
import app.flit.share.protocol.client.ProtocolClient
import app.flit.share.protocol.client.SendTarget
import app.flit.share.harness.shell.TermEnv
import app.flit.share.harness.shell.Theme
import app.flit.share.harness.shell.Tone
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

/** Cap on the in-memory command-name history shown by `history`. */
private const val MAX_HISTORY = 50

/**
 * Installed entry point for the interactive shell. With arguments, behaviour is
 * the unchanged one-shot CLI, reached through its compiled JVM facade. With no
 * arguments, the shell reads stdin and writes only through the injected sinks.
 */
fun main(argv: Array<String>) {
    if (argv.isNotEmpty()) {
        oneShotMain(argv)
        return
    }
    val theme = Theme.decide(environment())
    val session = Session()
    // One reader for the whole session: a fresh reader per call buffers ahead
    // and discards piped lines after the first.
    val reader = BufferedReader(InputStreamReader(System.`in`))
    // The redactor closes over live session secrets, so a value learned during
    // the session is masked on every later stdout/stderr line.
    val io = ReplIo(
        readLine = { reader.readLine() },
        // Hidden input: JDK Console.readPassword disables terminal echo when a
        // real console exists. No fallback to readLine, which would echo.
        readSecret = { prompt ->
            System.console()?.readPassword("%s: ", prompt)?.let { chars ->
                chars.copyOf()
            }
        },
        // Renderers sanitise peer/peer-supplied data with renderSafe before
        // styling; literal shell text is authored here and carries no secret.
        out = { line -> println(line) },
        err = { line -> System.err.println(line) },
        // The prompt must stay on the current line; println would move the
        // cursor down and make typed input appear below the prompt.
        rawOut = { text ->
            print(text)
            System.out.flush()
        },
    )
    // Group tokens are registered so help and completion cover the W4 surface.
    // parse-qr and bt-sim stay one-shot-only and are shown as boundaries.
    val groupSpecs = listOf(
        app.flit.share.harness.shell.CommandSpec(
            name = "circle", group = "Circle", helpLine = "circle commands: create join post poll vote file receipt pad role kick leave sync",
            detail = "Use a verb after circle. rekey is not a shell command; key rotation is host-side on departure.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "courier", group = "Carry", helpLine = "courier commands: drop carry receive status sweep",
            detail = "Bag copies are operator steps. The shell never moves bags or posts signed events.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "parcel", group = "Carry", helpLine = "parcel commands: encode decode",
            detail = "Camera and frame handoff are copy-only instructions. The shell pre-creates no staging directory.",
        ),

        app.flit.share.harness.shell.CommandSpec(
            name = "parse-qr", group = "Operator", helpLine = "one-shot QR screenshot decoder (not in shell)", available = false,
            detail = "Use flit-cli parse-qr from a terminal; its raw payload output is not routed through the shell redactor.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "bt-sim", group = "Operator", helpLine = "one-shot Bluetooth pipe benchmark (not in shell)", available = false,
            detail = "Use flit-cli bt-sim from a terminal; it calls exitProcess on failure.",
        ),
    )
    val registry = CommandRegistry(
        ShellCommands.builtins() + ShellDiscoveryCommands.commands() +
            ShellGetFlow.commands() + ShellSendFlow.commands() + ShellDownloadFlow.commands() +
            groupSpecs + ShellCircleCommands.commands() +
            ShellCourierCommands.commands().filterNot { it.name == "status" } +
            ShellParcelCommands.commands() + ShellTrustCommands.commands() +
            ShellQrCommands.commands() + ShellRelayCommands.commands() +
            ShellPanicCommands.commands(),
    )
    // One outer event loop owns collector startup and teardown. Repl's callback
    // is non-suspend, so a bounded inner runBlocking bridges each command; the
    // collector itself never wraps a suspend call in runCatching.
    val history = ArrayDeque<String>()
    val hostRuntime = HostRuntime(io, theme, session, reprompt = {
        io.rawOut(ShellPrompt.text(theme, "flit"))
    })
    // Raw input only on a real stdin TTY. A piped session keeps the original
    // readLine path byte-for-byte, even when FLIT_TTY=1 came from stdout.
    val editor = if (theme.interactive && stdinIsTty()) {
        runCatching { PosixLineEditor(io, registry, history, theme, secrets = { session.secrets() }) }.getOrNull()
    } else null
    val replIo = if (editor == null) io else io.copy(
        editor = editor,
        // Guided answers and hidden input live on fd 0 too. Route ordinary
        // answers through the editor and suspend raw mode (not close it) for a
        // password read, so the shell stays usable after the hidden prompt.
        readLine = { editor.readLine() },
        readSecret = { prompt -> editor.suspendEcho { io.readSecret?.invoke(prompt) } },
    )
    val status = runBlocking {
        val collector = startCollector(io, theme)
        val dispatch: suspend (List<String>, ReplIo) -> Int = { tokens, sinks ->
            shellDispatch(tokens, sinks, registry, theme, session, collector, history, hostRuntime)
        }
        val repl = Repl(registry, { tokens, sinks ->
            kotlinx.coroutines.runBlocking { dispatch(tokens, sinks) }
        }, replIo, theme)
        runReplGuarded(
            { repl.run() },
            editor,
        ) {
            collector.stop()
            hostRuntime.stop()
        }
    }
    session.clearSecrets()
    if (status != 0) exitProcess(status)
}

/**
 * Route one shell line. Factored out of the launcher so group-token routing is
 * reachable from in-memory tests. The first token is folded once here; registry
 * lookups are already case-insensitive. Only the command name is kept in
 * [history], so a pasted secret can never be replayed by `history`.
 */
internal suspend fun shellDispatch(
    tokens: List<String>,
    sinks: ReplIo,
    registry: CommandRegistry,
    theme: Theme,
    session: Session,
    collector: DiscoveryCollector,
    history: ArrayDeque<String>,
    hostRuntime: HostRuntime? = null,
): Int {
    val host = hostRuntime ?: HostRuntime(sinks, theme, session)
    val first = tokens.firstOrNull().orEmpty().lowercase(Locale.ROOT)
    // Only a registered, available, control-free canonical name is replayable.
    // A pasted ticket, a bare pin or an escape-bearing token is never stored.
    val canonical = registry.resolve(first)?.name?.takeIf { name ->
        name.isNotBlank() && name.length <= 128 && name.none { it.isISOControl() } &&
            registry.resolve(name)?.available == true
    }
    // On a TTY the editor records the submitted name in finishLine. Record
    // here only for the plain readLine path, so a name is never stored twice.
    if (canonical != null && sinks.editor == null) {
        val next = ShellHistory.append(history.toList(), canonical)
        history.clear()
        history.addAll(next)
    }
    val grouped = when (first) {
        "circle" -> {
            val t = listOf(tokens.getOrNull(1).orEmpty()) + tokens.drop(2)
            ShellCircleCommands.dispatch(t, sinks, theme, session,
                call = { argv -> oneShot(argv, sinks, "circle failed", session) })
        }
        "courier" -> {
            val t = listOf(tokens.getOrNull(1).orEmpty()) + tokens.drop(2)
            ShellCourierCommands.dispatch(t, sinks, theme,
                call = { argv -> oneShot(argv, sinks, "courier failed", session) })
        }
        "parcel" -> {
            val t = listOf(tokens.getOrNull(1).orEmpty()) + tokens.drop(2)
            ShellParcelCommands.dispatch(t, sinks, theme,
                call = { argv -> oneShot(argv, sinks, "parcel failed", session) })
        }
        // relay and panic keep the group token at index 0: both dispatchers
        // require it and read the verb at index 1. Rewriting the head turned
        // every explicit verb into a fixed usage refusal.
        else -> null
    }
    val name = if (grouped != null) "" else registry.resolve(first)?.name
    return when {
        grouped != null -> grouped
        name == "peers" || name == "find" || name == "use" || name == "info" ->
            ShellDiscoveryCommands.dispatch(tokens, sinks, theme, session, collector)
        name == "list" || name == "get" -> ShellGetFlow.dispatch(
            tokens, sinks, theme, session,
            fetchList = { target, token, pin -> fetchList(target, token, pin) },
            fetchFile = { target, token, pin, file -> fetchFile(target, token, pin, file) },
        )
        name == "host" || name == "share" || name == "ticket" -> ShellDownloadFlow.dispatch(
            tokens, sinks, theme, session,
            startHost = { argv -> host.start(argv) },
            hostStatus = { host.status() },
            stopHost = { host.stop() },
            useTicket = { argv -> oneShot(argv, sinks, "ticket request failed", session) },
        )
        name == "send" || name == "serve" -> ShellSendFlow.dispatch(
            tokens, sinks, theme, session,
            send = { target, files, offer, pin -> oneShotSend(target, files, offer, pin, sinks, session) },
            relaySend = { fp, files, pin, relay, token ->
                oneShotRelaySend(fp, files, pin, relay, token, sinks, session)
            },
            serveStart = { argv -> host.startServe(argv) },
            serveStatus = { host.status() },
            serveStop = { host.stop() },
        )
        name in setOf("create", "join", "post", "poll", "vote", "file", "receipt", "pad",
            "role", "kick", "leave", "sync") -> ShellCircleCommands.dispatch(
            tokens, sinks, theme, session,
            call = { argv -> oneShot(argv, sinks, "circle failed", session) },
        )
        name in setOf("drop", "carry", "receive", "sweep") -> ShellCourierCommands.dispatch(
            tokens, sinks, theme,
            call = { argv -> oneShot(argv, sinks, "courier command failed", session) },
        )
        name in setOf("encode", "decode") -> ShellParcelCommands.dispatch(
            tokens, sinks, theme,
            call = { argv -> oneShot(argv, sinks, "parcel command failed", session) },
        )
        name in setOf("gates", "pair", "trust") -> ShellTrustCommands.dispatch(
            tokens, sinks, theme, session,
            call = { argv -> oneShot(argv, sinks, "trust command failed", session) },
        )
        name == "qr" -> ShellQrCommands.dispatch(
            tokens, sinks, theme, session,
            sink = { pin -> sinks.out(ShellRedact.scrub(pin.toString(), session.secrets())) },
            selfCode = { null },
        )
        name == "relay" -> ShellRelayCommands.dispatch(
            tokens, sinks, theme,
            call = { argv -> oneShot(argv, sinks, "relay failed", session) },
        )
        name == "panic" -> ShellPanicCommands.dispatch(
            tokens, sinks, theme,
            call = { argv -> oneShot(argv, sinks, "panic failed", session) },
        )
        name == "history" -> {
            history.forEach { line ->
                sinks.out(theme.renderSafe(Tone.VALUE, line, session.secrets()))
            }
            0
        }
        name == "forget" -> {
            session.clearSecrets()
            sinks.out(theme.render(Tone.VALUE, "session secrets cleared"))
            0
        }
        else -> dispatchBuiltin(tokens, registry, theme, session, sinks)
    }
}

/**
 * One listen-only discovery daemon per shell session. A bind failure degrades
 * to an empty roster with one fixed line; it never ends the shell.
 */
private suspend fun startCollector(io: ReplIo, theme: Theme): DiscoveryCollector {
    val cache = PeerCache()
    val identity = app.flit.share.protocol.tls.TlsIdentity.generate("Flit shell")
    val own = app.flit.share.protocol.model.PeerInfo(
        alias = "Flit shell",
        version = app.flit.share.protocol.Protocol.VERSION,
        fingerprint = identity.fingerprint,
        port = app.flit.share.protocol.Protocol.DEFAULT_PORT,
        protocol = "https",
    )
    val collector = DiscoveryCollector(cache, app.flit.share.protocol.Protocol.MULTICAST_PORT, { own })
    val started = try {
        collector.start()
        true
    } catch (cancellation: kotlinx.coroutines.CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        false
    }
    if (!started) io.err(theme.render(Tone.WARN, "nearby discovery unavailable; peers will stay empty"))
    return collector
}

/** Minimal host[:port] parse for shell-supplied targets. */
private fun parseEndpoint(raw: String): Pair<String, Int>? {
    val value = raw.trim()
    if (value.isEmpty() || value.length > 256 || value.any { it.isISOControl() }) return null
    val host = value.substringBeforeLast(':')
    val portText = value.substringAfterLast(':')
    if (host.isEmpty() || portText.isEmpty() || portText.length > 5 ||
        !portText.all { it in '0'..'9' }
    ) return null
    val port = portText.toIntOrNull() ?: return null
    return if (port in 1..65535) host to port else null
}

/** Live catalogue read over the existing production client, pinned by session state. */
private suspend fun fetchList(
    target: String, token: String, pin: String?,
): app.flit.share.protocol.model.DownloadListResponse? {
    val parsed = parseEndpoint(target) ?: return null
    val identity = app.flit.share.protocol.tls.TlsIdentity.generate("Flit shell")
    return ProtocolClient(identity).use { client ->
        client.downloadList(SendTarget(parsed.first, parsed.second, true, expectServerFp = pin), token)
    }
}

/** Live single-file fetch; the client verifies both advertised digests. */
private suspend fun fetchFile(
    target: String,
    token: String,
    pin: String?,
    file: app.flit.share.protocol.model.DownloadFile,
): Boolean {
    val parsed = parseEndpoint(target) ?: return false
    val identity = app.flit.share.protocol.tls.TlsIdentity.generate("Flit shell")
    val dest = java.nio.file.Path.of("flit-downloads").also { java.nio.file.Files.createDirectories(it) }
    val name = runCatching { DownloadCli.downloadLandingName(file.fileName) }.getOrNull() ?: return false
    val out = dest.resolve(name)
    if (java.nio.file.Files.exists(out, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
    return ProtocolClient(identity).use { client ->
        var bytes: ByteArray? = null
        val ok = client.downloadFile(
            target = SendTarget(parsed.first, parsed.second, true, expectServerFp = pin),
            token = token,
            file = file,
            onBytes = { chunk -> bytes = chunk },
        )
        if (!ok) return@use false
        val chunk = bytes ?: return@use false
        val part = dest.resolve(".$name.part")
        runCatching {
            java.nio.file.Files.write(
                part, chunk,
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE,
            )
            if (java.nio.file.Files.exists(out, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                java.nio.file.Files.deleteIfExists(part)
                return@runCatching false
            }
            java.nio.file.Files.move(part, out)
            true
        }.getOrDefault(false)
    }
}

/**
 * Run a guided send in a child JVM. The one-shot entry calls exitProcess on
 * refusals, so invoking it in-process would kill the shell; subprocess output
 * is scrubbed before reaching any sink.
 */
private fun oneShotSend(
    target: String,
    files: List<String>,
    offer: String?,
    pin: String?,
    io: ReplIo,
    session: Session,
): Int {
    val argv = ArrayList<String>().apply {
        add("send"); add(target); addAll(files)
        if (!offer.isNullOrBlank()) { add("--pin"); add(offer) }
        if (!pin.isNullOrBlank()) { add("--host-fp"); add(pin) }
    }
    return runOneShot(argv, io, "send failed", redactionSecrets(session, argv))
}

/**
 * Bounded child-JVM host helper. Its streaming output passes through the same
 * redaction choke point as every other shell sink. The one raw ticket handoff
 * is printed once, only on an interactive terminal; a piped session never sees
 * the bearer token or the full fingerprint. Stop destroys the child, but the
 * host server and discovery may hold their ports until JVM exit.
 */
internal class HostRuntime(
    private val io: ReplIo,
    private val theme: Theme,
    private val session: Session,
    /** Redraw the prompt after background output so input stays on a visible line. */
    private val reprompt: () -> Unit = {},
) {
    @Volatile private var process: Process? = null
    @Volatile private var handoffShown = false
    @Volatile private var label = "host"

    fun start(argv: List<String>): Int = launch(argv, handoffTicket = true, jobLabel = "host")

    /** Start the real one-shot serve child so nearby devices can find this box. */
    fun startServe(argv: List<String>): Int = launch(argv, handoffTicket = false, jobLabel = "serve")

    private fun launch(argv: List<String>, handoffTicket: Boolean, jobLabel: String): Int {
        if (process?.isAlive == true) return 2
        val java = System.getProperty("java.home") + "/bin/java"
        val cp = System.getProperty("java.class.path")
        val child = try {
            ProcessBuilder(
                listOf(java, "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn", "-cp", cp,
                    "app.flit.share.harness.HarnessKt") + argv,
            ).redirectErrorStream(true).start()
        } catch (_: Exception) {
            return 1
        }
        process = child
        label = jobLabel
        Thread {
            try {
                val reader = child.inputStream.bufferedReader()
                fun emit(line: String) {
                    val isTicket = line.contains("download code flit://get?")
                    val text = if (handoffTicket && isTicket && theme.interactive && !handoffShown) {
                        handoffShown = true
                        line
                    } else ShellRedact.scrub(line, session.secrets())
                    if (theme.interactive) io.out("")
                    io.out(text)
                }
                while (true) {
                    val line = reader.readLine() ?: break
                    emit(line)
                    // Drain lines already buffered so one burst gets one prompt.
                    while (reader.ready()) emit(reader.readLine() ?: break)
                    // The prompt was printed raw before this background burst;
                    // without a redraw the user has no visible input line.
                    if (theme.interactive) reprompt()
                }
            } catch (_: Exception) {
                // A destroyed child ends the stream; no status is inferred here.
            }
        }.apply {
            name = "flit-$jobLabel-output"
            isDaemon = true
        }.start()
        return 0
    }

    fun status(): String = when {
        process == null -> "$label idle"
        process?.isAlive == true -> "$label running"
        else -> "$label stopped"
    }

    fun stop() {
        process?.destroy()
        process = null
    }
}

/**
 * Relay send reaches the unchanged one-shot `send` in a child JVM so its
 * exitProcess stays out of the shell. The receiver fingerprint is the target;
 * --relay names the pairer and --token is opt-in. TLS runs inside the pipe and
 * the pin is a typed value or that same fingerprint, never an announced one.
 */
private fun oneShotRelaySend(
    fp: String,
    files: List<String>,
    pin: String?,
    relay: String,
    token: String?,
    io: ReplIo,
    session: Session,
): Int {
    val argv = ArrayList<String>().apply {
        add("send"); add(fp); addAll(files)
        if (!token.isNullOrBlank()) { add("--token"); add(token) }
        add("--relay"); add(relay)
        if (!pin.isNullOrBlank()) { add("--host-fp"); add(pin) }
    }
    return runOneShot(argv, io, "relay send failed", redactionSecrets(session, argv))
}

/** Route a W4 command through the unchanged one-shot entry in a child JVM. */
private fun oneShot(argv: List<String>, io: ReplIo, failureBody: String, session: Session): Int =
    runOneShot(argv, io, failureBody, redactionSecrets(session, argv))

/**
 * Session secrets plus every value following a sensitive flag in the child
 * argv. A user-supplied invite need not be 64-hex to be a bearer value; the
 * child echoes it, so it must be masked before either sink sees the line.
 */
private fun redactionSecrets(session: Session, argv: List<String>): Set<String> {
    val flags = setOf("--invite", "--token", "--pin", "--host-fp", "--key", "--text", "--note", "--fp", "--origin")
    val out = session.secrets().toMutableSet()
    argv.forEachIndexed { i, token ->
        if (token in flags) argv.getOrNull(i + 1)?.let { out.add(it) }
    }
    return out
}

/**
 * Run an unchanged one-shot command in a child JVM; exitProcess stays there.
 * stdout and stderr are merged and drained on one stream: reading one to EOF
 * before the other can deadlock when the child fills the unread pipe.
 */
private fun runOneShot(argv: List<String>, io: ReplIo, failureBody: String, secrets: Collection<String>): Int {
    return try {
        val java = System.getProperty("java.home") + "/bin/java"
        val cp = System.getProperty("java.class.path")
        val proc = ProcessBuilder(
            listOf(java, "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn", "-cp", cp,
                "app.flit.share.harness.HarnessKt") + argv,
        ).redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().readLines().forEach { line ->
            io.out(ShellRedact.scrub(line, secrets))
        }
        proc.waitFor()
    } catch (_: Exception) {
        io.err(failureBody)
        1
    }
}

/** Resolves the compiled one-shot facade without naming a generated class. */
private fun oneShotMain(argv: Array<String>) {
    val facade = Class.forName("app.flit.share.harness.HarnessKt")
    val method = facade.getMethod("main", Array<String>::class.java)
    method.invoke(null, argv as Any)
}

/**
 * fd0 TTY probe. FLIT_TTY comes from stdout and cannot authorize raw input;
 * this checks the stream that actually supplies keystrokes. Fail closed when
 * the Linux proc link is unavailable.
 */
private fun stdinIsTty(): Boolean = runCatching {
    java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/fd/0")).toString().trim()
}.getOrNull()?.let { target ->
    target.startsWith("/dev/pts/") || target.startsWith("/dev/tty") || target == "/dev/console"
} ?: false

private fun environment(): TermEnv = TermEnv(
    flitTty = System.getenv("FLIT_TTY"),
    noColor = System.getenv("NO_COLOR"),
    term = System.getenv("TERM"),
    fd1Target = runCatching { java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/fd/1")).toString() }
        .getOrNull(),
    consoleAttached = System.console() != null,
)

/** Builtins owned by the shell; every other token is an unchanged one-shot. */
private fun dispatchBuiltin(
    tokens: List<String>,
    registry: CommandRegistry,
    theme: Theme,
    session: Session,
    io: ReplIo,
): Int {
    when (registry.resolve(tokens[0])?.name) {
        "help" -> {
            val topic = tokens.getOrNull(1)
            if (topic == null) ShellHelp.index(registry, theme, io.out)
            else if (!ShellHelp.topic(topic, registry, theme, io.out)) return 2
            return 0
        }
        "clear" -> {
            // A plain theme is defined by no control bytes, even on a TTY with
            // NO_COLOR or TERM=dumb. Screen control needs both gates.
            if (theme.colors && theme.interactive) io.out("\u001B[2J\u001B[H")
            return 0
        }
        "set" -> {
            // No persisted settings in W1; show only neutral session state.
            val shown = session.redacted()
            io.out(theme.render(Tone.VALUE, "target=${shown.currentTarget ?: "<unset>"}"))
            io.out(theme.render(Tone.VALUE, "pin=${shown.currentPeerFp ?: "<unset>"}"))
            return 0
        }
        "complete" -> {
            val prefix = tokens.getOrNull(1).orEmpty()
            registry.completions(prefix).forEach(io.out)
            return 0
        }
        "status" -> {
            val shown = session.redacted()
            io.out(theme.render(Tone.VALUE, "shell interactive=${theme.interactive} color=${theme.colors}"))
            io.out(theme.render(Tone.VALUE, "target=${shown.currentTarget ?: "<unset>"}"))
            return 0
        }
    }
    // W1 has no in-process network command. The one-shot entry remains the
    // reachable route and is invoked only by the installed flit-cli launcher.
    // Fixed body: an unknown first token may be a pasted secret, so it is
    // never echoed even after scrubbing.
    io.err(theme.render(Tone.WARN, "command unavailable in the shell"))
    return 4
}
