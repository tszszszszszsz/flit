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
    val registry = CommandRegistry(
        ShellCommands.builtins() + ShellDiscoveryCommands.commands() +
            ShellGetFlow.commands() + ShellSendFlow.commands(),
    )
    // One outer event loop owns collector startup and teardown. Repl's callback
    // is non-suspend, so a bounded inner runBlocking bridges each discovery
    // command; the collector itself never wraps a suspend call in runCatching.
    val status = runBlocking {
        val collector = startCollector(io, theme)
        val dispatch: suspend (List<String>, ReplIo) -> Int = { tokens, sinks ->
            val name = registry.resolve(tokens.firstOrNull().orEmpty())?.name
            when (name) {
                "peers", "find", "use", "info" ->
                    ShellDiscoveryCommands.dispatch(tokens, sinks, theme, session, collector)
                "list", "get" -> ShellGetFlow.dispatch(
                    tokens, sinks, theme, session,
                    fetchList = { target, token, pin -> kotlinx.coroutines.runBlocking { fetchList(target, token, pin) } },
                    fetchFile = { target, token, pin, file -> kotlinx.coroutines.runBlocking { fetchFile(target, token, pin, file) } },
                )
                "send", "serve" -> ShellSendFlow.dispatch(
                    tokens, sinks, theme, session,
                    send = { target, files, offer, pin -> oneShotSend(target, files, offer, pin, sinks) },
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
    return try {
        val java = System.getProperty("java.home") + "/bin/java"
        val cp = System.getProperty("java.class.path")
        val args = listOf(java, "-cp", cp) + argv
        val proc = ProcessBuilder(args).redirectErrorStream(false).start()
        val stdout = proc.inputStream.bufferedReader().readLines()
        val stderr = proc.errorStream.bufferedReader().readLines()
        val code = proc.waitFor()
        stdout.forEach { io.out(ShellRedact.scrub(it, emptySet())) }
        stderr.forEach { io.err(ShellRedact.scrub(it, emptySet())) }
        code
    } catch (_: Exception) {
        io.err("send failed")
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
