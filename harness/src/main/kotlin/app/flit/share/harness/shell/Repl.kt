package app.flit.share.harness.shell

/**
 * Optional line source for a real interactive terminal. Injected only by the
 * launcher when a real TTY is present. When null, [ReplIo.readLine] is used
 * exactly as before. Terminal state is owned by the editor and restored in
 * [close], which is idempotent.
 */
interface InteractiveLineSource {
    /** One line, or null at EOF/Ctrl-D. Ctrl-C returns an empty line (cancel). */
    fun readLine(): String?

    /**
     * Temporarily leave raw mode for a hidden-input read, then resume it.
     * Unlike [close], this keeps the source usable for later lines.
     */
    fun suspendEcho(block: () -> CharArray?): CharArray?

    /** Restore terminal state; safe to call more than once. */
    fun close()
}

/**
 * Every stream the read-eval-print loop touches. [readLine] returns null at EOF;
 * [readSecret] is never called by the loop itself, only by injected command
 * handlers that need hidden input. The same sinks are handed to [dispatch] so
 * a command cannot bypass the shell's output boundary.
 */
data class ReplIo(
    val readLine: () -> String?,
    val out: (String) -> Unit,
    val err: (String) -> Unit,
    /**
     * Prompt sink: unlike [out], it must not append a newline, otherwise the
     * cursor moves to the next line and input is typed below the prompt.
     */
    val rawOut: (String) -> Unit = { out(it) },
    val readSecret: ((String) -> CharArray?)? = null,
    /** Raw terminal line source. Null keeps the readLine path exactly as before. */
    val editor: InteractiveLineSource? = null,
)

/**
 * Run the loop with guaranteed terminal restore. The editor is closed before
 * the launcher's own cleanup, even when [run] throws, so a raw-mode session
 * never leaves the caller's terminal altered.
 */
internal fun runReplGuarded(
    run: () -> Int,
    editor: InteractiveLineSource?,
    cleanup: () -> Unit,
): Int = try {
    run()
} finally {
    try {
        editor?.close()
    } finally {
        cleanup()
    }
}

/** Whether the loop should read another line or return to the launcher. */
enum class Control { CONTINUE, EXIT }

/** Result of one input line. [status] is a command status, never a version. */
data class ReplOutcome(val status: Int, val control: Control)

/**
 * A small, bounded shell loop. It owns only line reading, prompting, exit
 * routing and status bookkeeping: command semantics, including unknown names,
 * belong to the injected [dispatch]. Any failure in [dispatch] is recorded and
 * the loop keeps going, so one bad command can never end the session.
 *
 * Nothing here reads a real console, calls System.console(), or echoes input:
 * [step] uses [io] for its only output and calls neither [ReplIo.readLine] nor
 * [ReplIo.readSecret].
 */
class Repl(
    private val registry: CommandRegistry,
    private val dispatch: (List<String>, ReplIo) -> Int,
    private val io: ReplIo,
    private val theme: Theme,
    private val cliName: String = "flit",
) {
    /** Status of the most recent dispatched command; failures log a non-zero value. */
    internal var lastStatus: Int = 0
        private set

    private var started = false

    /** Print the greeting, then read until EOF or an exit command. */
    fun run(): Int {
        ShellBanner.lines(cliName, theme, firstRun = !started).forEach(io.out)
        started = true
        while (true) {
            val prompt = ShellPrompt.text(theme, cliName)
            if (prompt.isNotEmpty()) io.rawOut(prompt)
            val editor = io.editor
            val line = if (editor != null) editor.readLine() else io.readLine()
            if (line == null) {
                // EOF ends the loop with status 0. It is not a command result:
                // lastStatus is deliberately left exactly as step() set it.
                return 0
            }
            val outcome = step(line)
            if (outcome.control == Control.EXIT) return outcome.status
        }
    }

    /**
     * Process one already-read line. Pure with respect to input: the line is
     * tokenized, exit is recognised, everything else is delegated to [dispatch].
     * Blank lines, comments and over-long lines produce no dispatch call.
     */
    fun step(line: String): ReplOutcome {
        val tokens = ShellLine.tokenize(line)
        if (tokens.isEmpty()) return ReplOutcome(lastStatus, Control.CONTINUE)

        if (isExit(tokens[0])) {
            lastStatus = 0
            return ReplOutcome(0, Control.EXIT)
        }

        val status = try {
            dispatch(tokens, io)
        } catch (failure: Throwable) {
            // A fatal VM condition is not a command failure; let it terminate.
            if (failure is VirtualMachineError) throw failure
            // Never echo the input line or the failure text: either may hold
            // a pasted secret. Every other throwable still returns to the prompt.
            io.err(theme.render(Tone.ERROR, "command failed"))
            1
        }
        lastStatus = status
        return ReplOutcome(status, Control.CONTINUE)
    }

    private fun isExit(token: String): Boolean =
        token.equals("exit", ignoreCase = true) ||
            registry.resolve(token)?.name.equals("exit", ignoreCase = true)
}

/** Bounded greeting. Line 1 always names the CLI, `help` and `exit`. */
object ShellBanner {
    fun lines(cliName: String, theme: Theme, firstRun: Boolean): List<String> {
        // The name is injected by the launcher; strip control bytes so a plain
        // theme can never emit an ESC byte through caller-supplied text.
        val name = cliName.filter { !it.isISOControl() }
        val prefix = if (name.isEmpty()) "" else "$name  "
        val greeting = theme.render(Tone.HEADING, "${prefix}help lists commands; exit leaves the shell")
        if (!firstRun) return listOf(greeting)
        return listOf(greeting, theme.render(Tone.MUTED, "Use help to explain a command."))
    }
}

/** Prompt text exists only for an interactive terminal; otherwise it is empty. */
object ShellPrompt {
    fun text(theme: Theme, label: String?): String {
        if (!theme.interactive) return ""
        val safe = label?.filter { !it.isISOControl() }?.takeIf { it.isNotBlank() } ?: "flit"
        return theme.render(Tone.PROMPT, "$safe> ")
    }
}
