package app.flit.share.harness

import app.flit.share.harness.shell.CommandRegistry
import app.flit.share.harness.shell.DiscoveryCollector
import app.flit.share.harness.shell.Repl
import app.flit.share.harness.shell.ReplIo
import app.flit.share.harness.shell.Session
import app.flit.share.harness.shell.PeerCache
import app.flit.share.harness.shell.ShellCommands
import app.flit.share.harness.shell.ShellDiscoveryCommands
import app.flit.share.harness.shell.ShellGetFlow
import app.flit.share.harness.shell.ShellSendFlow
import app.flit.share.harness.shell.ShellHelp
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
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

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
            name = "trust", group = "Operator", helpLine = "trust commands: gates trust pair",
            detail = "Trust gates stay off by default; enabling needs a nonempty roster and a shared fingerprint.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "gates", group = "Operator", helpLine = "show or change shell-local prepare gates",
            detail = "Gate state is shell-local; the host prepare gates remain off.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "pair", group = "Operator", helpLine = "pair a circle peer with invite and TLS anchor",
            detail = "Shell-only onboarding through circle join with an invite and a 64-hex host pin.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "qr", group = "Operator", helpLine = "show, scan or add a pairing code",
            detail = "Only flit://add codes with a LAN address are accepted; adding a pin requires a TTY confirmation.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "relay", group = "Operator", helpLine = "relay setup or status",
            detail = "Relay is opt-in and last. The harness send path has no relay route; setup starts no daemon.",
        ),
        app.flit.share.harness.shell.CommandSpec(
            name = "panic", group = "Operator", helpLine = "send an informational panic check-in",
            detail = "A 200 means accepted, not delivered. Forwarding is not available.",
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
            ShellGetFlow.commands() + ShellSendFlow.commands() +
            groupSpecs + ShellCircleCommands.commands() +
            ShellCourierCommands.commands().filterNot { it.name == "status" } +
            ShellParcelCommands.commands() + ShellTrustCommands.commands() +
            ShellQrCommands.commands() + ShellRelayCommands.commands() +
            ShellPanicCommands.commands(),
    )
    // One outer event loop owns collector startup and teardown. Repl's callback
    // is non-suspend, so a bounded inner runBlocking bridges each discovery
    // command; the collector itself never wraps a suspend call in runCatching.
    val status = runBlocking {
        val collector = startCollector(io, theme)
        val dispatch: suspend (List<String>, ReplIo) -> Int = { tokens, sinks ->
            val first = tokens.firstOrNull().orEmpty()
            val grouped = when (first) {
                "circle" -> {
                    val t = listOf(tokens.getOrNull(1).orEmpty()) + tokens.drop(2)
                    ShellCircleCommands.dispatch(t, sinks, theme, session, call = { argv -> oneShot(argv, sinks, "circle failed") })
                }
                "courier" -> {
                    val t = listOf(tokens.getOrNull(1).orEmpty()) + tokens.drop(2)
                    ShellCourierCommands.dispatch(t, sinks, theme, call = { argv -> oneShot(argv, sinks, "courier failed") })
                }
                "parcel" -> {
                    val t = listOf(tokens.getOrNull(1).orEmpty()) + tokens.drop(2)
                    ShellParcelCommands.dispatch(t, sinks, theme, call = { argv -> oneShot(argv, sinks, "parcel failed") })
                }
                "relay" -> {
                    val t = listOf("setup") + tokens.drop(1)
                    ShellRelayCommands.dispatch(t, sinks, theme, call = { argv -> oneShot(argv, sinks, "relay failed") })
                }
                "panic" -> {
                    val t = listOf("send") + tokens.drop(1)
                    ShellPanicCommands.dispatch(t, sinks, theme, call = { argv -> oneShot(argv, sinks, "panic failed") })
                }
                else -> null
            }
            val name = if (grouped != null) "" else registry.resolve(first)?.name
            when {
                grouped != null -> grouped
                name == "peers" || name == "find" || name == "use" || name == "info" ->
                    ShellDiscoveryCommands.dispatch(tokens, sinks, theme, session, collector)
                name == "list" || name == "get" -> ShellGetFlow.dispatch(
                    tokens, sinks, theme, session,
                    fetchList = { target, token, pin -> kotlinx.coroutines.runBlocking { fetchList(target, token, pin) } },
                    fetchFile = { target, token, pin, file -> kotlinx.coroutines.runBlocking { fetchFile(target, token, pin, file) } },
                )
                name == "send" || name == "serve" -> ShellSendFlow.dispatch(
                    tokens, sinks, theme, session,
                    send = { target, files, offer, pin -> oneShotSend(target, files, offer, pin, sinks) },
                )
                name in setOf("create", "join", "post", "poll", "vote", "file", "receipt", "pad",
                    "role", "kick", "leave", "sync") -> ShellCircleCommands.dispatch(
                    tokens, sinks, theme, session, call = { argv -> oneShot(argv, sinks, "circle failed") },
                )
                name in setOf("drop", "carry", "sweep") -> ShellCourierCommands.dispatch(
                    tokens, sinks, theme, call = { argv -> oneShot(argv, sinks, "courier command failed") },
                )
                name in setOf("encode", "decode") -> ShellParcelCommands.dispatch(
                    tokens, sinks, theme, call = { argv -> oneShot(argv, sinks, "parcel command failed") },
                )
                name in setOf("gates", "pair") -> ShellTrustCommands.dispatch(
                    tokens, sinks, theme, session, call = { argv -> oneShot(argv, sinks, "trust command failed") },
                )
                name == "qr" -> ShellQrCommands.dispatch(
                    tokens, sinks, theme, session,
                    sink = { pin -> sinks.out(ShellRedact.scrub(pin.toString(), session.secrets())) },
                    selfCode = { null },
                )
                name == "relay" -> ShellRelayCommands.dispatch(
                    tokens, sinks, theme, call = { argv -> oneShot(argv, sinks, "relay command failed") },
                )
                name == "panic" -> ShellPanicCommands.dispatch(
                    tokens, sinks, theme, call = { argv -> oneShot(argv, sinks, "panic command failed") },
                )
                else -> dispatchBuiltin(tokens, registry, theme, session, sinks)
            }
        }
        val repl = Repl(registry, { tokens, sinks ->
            kotlinx.coroutines.runBlocking { dispatch(tokens, sinks) }
        }, io, theme)
        try {
            repl.run()
        } finally {
            collector.stop()
        }
    }
    session.clearSecrets()
    if (status != 0) exitProcess(status)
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
): Int {
    val argv = ArrayList<String>().apply {
        add("send"); add(target); addAll(files)
        if (!offer.isNullOrBlank()) { add("--pin"); add(offer) }
        if (!pin.isNullOrBlank()) { add("--host-fp"); add(pin) }
    }
    return runOneShot(argv, io, "send failed")
}

/** Route a W4 command through the unchanged one-shot entry in a child JVM. */
private fun oneShot(argv: List<String>, io: ReplIo, failureBody: String): Int =
    runOneShot(argv, io, failureBody)

/** Run an unchanged one-shot command in a child JVM; exitProcess stays there. */
private fun runOneShot(argv: List<String>, io: ReplIo, failureBody: String): Int {
    return try {
        val java = System.getProperty("java.home") + "/bin/java"
        val cp = System.getProperty("java.class.path")
        val proc = ProcessBuilder(
            listOf(java, "-cp", cp, "app.flit.share.harness.HarnessKt") + argv,
        ).redirectErrorStream(false).start()
        val stdout = proc.inputStream.bufferedReader().readLines()
        val stderr = proc.errorStream.bufferedReader().readLines()
        val code = proc.waitFor()
        stdout.forEach { io.out(ShellRedact.scrub(it, emptySet())) }
        stderr.forEach { io.err(ShellRedact.scrub(it, emptySet())) }
        code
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
            if (theme.interactive) io.out("\u001B[2J\u001B[H")
            return 0
        }
        "set" -> {
            // No persisted settings in W1; show only neutral session state.
            val shown = session.redacted()
            io.out(theme.render(Tone.VALUE, "target=${shown.currentTarget ?: "<unset>"}"))
            io.out(theme.render(Tone.VALUE, "pin=${shown.currentPeerFp ?: "<unset>"}"))
            return 0
        }
        "history", "complete" -> {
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
