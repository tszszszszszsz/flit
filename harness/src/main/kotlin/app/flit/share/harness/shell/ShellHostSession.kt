package app.flit.share.harness.shell

import app.flit.share.harness.DownloadCli
import app.flit.share.harness.ParsedArgs
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Bounded, caller-owned lifecycle around the one-shot [DownloadCli.host] command.
 *
 * This is *not* a permanent daemon. `host` is a helper started by a shell command:
 * the caller starts it, keeps the handle, and drops it when the command finishes or
 * the shell exits. The helper runs on a single daemon thread; [start] returns as
 * soon as that thread is launched, so the prompt is never blocked by the host's
 * long-lived serve loop. [status] reports the observed phase.
 *
 * STOP IS NOT GRACEFUL TEARDOWN. [stop]/[close] only interrupt the helper thread and
 * mark the session STOPPED (reported as "abandoned"). They do not, and cannot, close
 * the ProtocolServer or UdpDiscovery that [DownloadCli.host] creates and owns.
 * `host` blocks in a `while (true) Thread.sleep(...)` loop with no cancellation seam
 * for closing those resources; the only cleanup it installs is a JVM shutdown hook.
 * The child's TCP/UDP sockets therefore stay bound until JVM exit, and a later
 * [start] on the same ports can fail to rebind. A stopped session is abandoned, not
 * torn down: the caller must not assume the ports were released.
 *
 * OPEN BOUNDARY: deterministic teardown requires a cancellation seam inside
 * [DownloadCli.host] (or an injected handle to its server/discovery) so that [stop]
 * can close them. No such seam exists in this scope, so the boundary is recorded as
 * open rather than claimed as solved; this class does not reimplement server,
 * catalogue, TLS or discovery logic to fake it.
 *
 * Composition is strictly by argv: shell tokens are folded into the same argv the
 * one-shot `flit-cli host` uses, parsed with the shared [ParsedArgs], and handed to
 * [DownloadCli.host]. This class never calls `HarnessKt.main`, never calls
 * `exitProcess`, and never reimplements server, catalogue, TLS or discovery logic.
 *
 * Recorded boundary: [DownloadCli.host] owns its own JVM streams for the one-time
 * ticket handoff and its own refusal lines, and installs a shutdown hook for server
 * cleanup at JVM exit. Those bytes are not routed through [out]/[err] by this class;
 * the integrator must pass that one-time handoff through the TTY sink and any further
 * display through [ShellRedact]. No value here is echoed to a sink: status and error
 * lines are fixed text, so no token, version, tag, full pin or ESC byte is emitted.
 */
class ShellHostSession(
    private val out: (String) -> Unit,
    private val err: (String) -> Unit,
) : AutoCloseable {

    /** Test seam: receives the exact argv built for [DownloadCli.host]. */
    internal fun interface HostLauncher {
        fun launch(argv: List<String>): Int
    }

    internal constructor(
        out: (String) -> Unit,
        err: (String) -> Unit,
        launcher: HostLauncher,
    ) : this(out, err) {
        this.launcher = launcher
    }

    private var launcher: HostLauncher = HostLauncher { argv ->
        runBlocking { DownloadCli.host(ParsedArgs(argv.toTypedArray())) }
    }

    private val phase = AtomicReference(Phase.IDLE)
    private val stopped = AtomicBoolean(false)
    @Volatile private var exitCode = 0
    @Volatile private var thread: Thread? = null

    /**
     * `0` = helper launched; `2` = refused before any helper was started.
     *
     * A start after [stop] is permitted by this class, but because the abandoned
     * child may still hold its ports until JVM exit, a real [DownloadCli.host]
     * launch on the same ports can refuse to rebind. That is the open boundary
     * documented on the class, not a teardown this class can perform.
     */
    fun start(args: List<String>): Int {
        if (phase.get() == Phase.RUNNING) {
            err(ERR_BUSY)
            return BAD_ARGS
        }
        val argv = buildArgv(args)
        if (argv == null) {
            err(ERR_BAD_ARGS)
            return BAD_ARGS
        }

        stopped.set(false)
        exitCode = 0
        phase.set(Phase.RUNNING)
        val snapshot = argv
        thread = Thread {
            val code = try {
                launcher.launch(snapshot)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                1
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                1
            }
            if (!stopped.get()) {
                exitCode = code
                phase.set(if (code == 0) Phase.STOPPED else Phase.FAILED)
            }
        }.apply {
            name = "flit-host-helper"
            isDaemon = true
        }
        thread?.start()
        return STARTED
    }

    /**
     * Idempotent; emits no value. Interrupt the helper thread and move to STOPPED,
     * reported by [status] as abandoned. This does not close the child-owned server
     * or discovery: [DownloadCli.host] has no cancellation seam and cleans them up
     * only in its JVM shutdown hook, so their ports may stay bound until JVM exit.
     */
    fun stop() {
        if (phase.get() == Phase.IDLE) return
        stopped.set(true)
        phase.set(Phase.STOPPED)
        thread?.interrupt()
        thread = null
    }

    /**
     * Value-free, secret-free view of the helper phase. STOPPED is deliberately
     * reported as "abandoned": [stop] interrupts the helper but cannot close the
     * child-owned server/discovery, whose ports may remain bound until JVM exit.
     */
    fun status(): String = when (phase.get()) {
        Phase.IDLE -> "host idle"
        Phase.RUNNING -> "host running"
        Phase.STOPPED -> "host abandoned (child server/discovery may remain bound until JVM exit)"
        Phase.FAILED -> "host failed (exit $exitCode)"
    }

    override fun close() = stop()

    /**
     * Fold shell tokens into a canonical `host` argv. The command token is
     * optional (`host`, its alias `share`, or absent); a value is never rewritten,
     * only refused. Tickets and control bytes are refused so a pasted bearer value
     * can never reach a process boundary or a terminal.
     */
    private fun buildArgv(args: List<String>): List<String>? {
        if (args.isEmpty() || args.size > MAX_TOKENS) return null
        val first = args[0]
        val body = if (first.equals(COMMAND, ignoreCase = true) ||
            first.equals(ALIAS, ignoreCase = true)
        ) args.drop(1) else args
        var total = COMMAND.length
        for (token in body) {
            if (token.isEmpty() || token.length > MAX_TOKEN_CHARS) return null
            if (token.any { it.isISOControl() }) return null
            if (token.startsWith(TICKET_PREFIX, ignoreCase = true)) return null
            total += token.length
            if (total > MAX_TOTAL_CHARS) return null
        }
        return listOf(COMMAND) + body
    }

    private enum class Phase { IDLE, RUNNING, STOPPED, FAILED }

    private companion object {
        const val STARTED = 0
        const val BAD_ARGS = 2
        const val COMMAND = "host"
        const val ALIAS = "share"
        const val TICKET_PREFIX = "flit://"
        const val MAX_TOKENS = 64
        const val MAX_TOKEN_CHARS = 512
        const val MAX_TOTAL_CHARS = 4096
        const val ERR_BUSY = "!! host already running"
        const val ERR_BAD_ARGS = "!! host refused unsafe arguments"
    }
}
