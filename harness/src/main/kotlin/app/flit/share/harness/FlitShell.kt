package app.flit.share.harness

import app.flit.share.harness.shell.CommandRegistry
import app.flit.share.harness.shell.DiscoveryCollector
import app.flit.share.harness.shell.Repl
import app.flit.share.harness.shell.ReplIo
import app.flit.share.harness.shell.Session
import app.flit.share.harness.shell.PeerCache
import app.flit.share.harness.shell.ShellCommands
import app.flit.share.harness.shell.ShellDiscoveryCommands
import app.flit.share.harness.shell.ShellHelp
import app.flit.share.harness.shell.ShellRedact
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
        // Renderers sanitise peer/peer-supplied data with renderSafe before
        // styling; literal shell text is authored here and carries no secret.
        out = { line -> println(line) },
        err = { line -> System.err.println(line) },
    )
    val registry = CommandRegistry(ShellCommands.builtins() + ShellDiscoveryCommands.commands())
    // One outer event loop owns collector startup and teardown. Repl's callback
    // is non-suspend, so a bounded inner runBlocking bridges each discovery
    // command; the collector itself never wraps a suspend call in runCatching.
    val status = runBlocking {
        val collector = startCollector(io, theme)
        val dispatch: suspend (List<String>, ReplIo) -> Int = { tokens, sinks ->
            val name = registry.resolve(tokens.firstOrNull().orEmpty())?.name
            if (name in setOf("peers", "find", "use", "info")) {
                ShellDiscoveryCommands.dispatch(tokens, sinks, theme, session, collector)
            } else dispatchBuiltin(tokens, registry, theme, session, sinks)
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
