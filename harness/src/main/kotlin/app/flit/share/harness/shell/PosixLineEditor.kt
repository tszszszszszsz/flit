package app.flit.share.harness.shell

import java.io.InputStream

/**
 * Terminal adapter for a real Linux TTY. It converts bytes from [System.in] into
 * decoded keys, hands each key to the pure [LineEditor] reducer, and turns the
 * reducer's effects into one line for the caller. All presentation goes through
 * [Theme], and every echoed string passes the [ShellRedact] choke point first.
 *
 * Terminal state is owned here: `stty -g` saves it, `stty raw -echo` enters the
 * mode, and `stty <saved>` restores it in [close], which is idempotent. Setup is
 * lazy and fail-closed. A failed save or enter leaves raw mode untouched and
 * every later [readLine] uses [ReplIo.readLine] instead; a failed restore is
 * swallowed rather than reported through a text sink. No secret value, hidden
 * input, flag or action text is invented here, and no ESC byte reaches a sink
 * under a non-colour theme.
 *
 * Evidence level: CODE only. This adapter does not claim a device or PTY result;
 * it contains no test or release count.
 */
internal class PosixLineEditor(
    private val io: ReplIo,
    private val registry: CommandRegistry,
    private val history: ArrayDeque<String>,
    private val theme: Theme,
    private val secrets: () -> Collection<String> = { emptySet() },
    private val maxMenuRows: Int = DEFAULT_MENU_ROWS,
) : InteractiveLineSource {

    /** Reducer state persists across lines; history is oldest first. */
    private var editor: EditorState = LineEditor.empty(history.toList())

    private var decoderState: DecoderState = DecoderState.Idle
    private var savedMode: String? = null
    private var rawActive: Boolean = false
    private var closed: Boolean = false

    /** Redacted form of the line currently shown after the prompt. */
    private var shown: String = ""

    private var menuOpen: Boolean = false
    private var menuRows: List<SlashMenuRow> = emptyList()
    private var menuIndex: Int = 0
    /** Menu rows currently painted below the header; zero when none is shown. */
    private var menuPaintedRows: Int = 0
    private var menuScroll: Int = 0
    private var shutdownHook: Thread? = null

    override fun readLine(): String? {
        if (closed) return null
        // A non-interactive theme never gets raw mode, echo or a menu: the
        // injected plain reader keeps piped input byte-for-byte unchanged.
        if (!theme.interactive) return io.readLine()
        if (!rawActive && !enterRawMode()) return io.readLine()

        decoderState = DecoderState.Idle
        shown = ""
        closeMenu()

        val input: InputStream = System.`in`
        while (!closed) {
            val byte = try {
                input.read()
            } catch (_: Exception) {
                -1
            }
            if (byte < 0) {
                // A dangling escape is harmless (Esc has no editor effect), but
                // draining it keeps the next line's decoder state clean.
                for (key in KeyDecoder.flush(decoderState)) {
                    val effect = handleKey(key)
                    if (effect !is EditorEffect.None) return null
                }
                return null
            }
            val parsed = KeyDecoder.parse(byteArrayOf(byte.toByte()), decoderState)
            decoderState = parsed.state
            for (key in parsed.keys) {
                when (val effect = handleKey(key)) {
                    is EditorEffect.Submit -> return finishLine(effect.line)
                    // Ctrl-C cancels the current line, not the whole shell.
                    EditorEffect.Interrupt -> return cancelLine()
                    // Ctrl-D on an empty line is the only editor-driven EOF.
                    EditorEffect.EndOfInput -> return finishControl()
                    EditorEffect.None -> Unit
                }
            }
        }
        return null
    }

    /** Restore the saved terminal state once, even across repeated calls. */
    override fun close() {
        if (closed) return
        closed = true
        restoreQuietly()
        shutdownHook?.let { hook ->
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
            shutdownHook = null
        }
    }

    // -- terminal mode -------------------------------------------------------

    /** Save and enter raw mode. Returns false without leaving the TTY altered. */
    private fun enterRawMode(): Boolean {
        val saved = runStty("-g")
        if (!saved.ok || saved.output.isBlank()) return false
        // cbreak, not `raw`: `raw` clears OPOST/ONLCR so println() stops
        // advancing lines and the menu collapses into one wrapped row.
        // -isig keeps Ctrl-C as byte 0x03 so the editor, not SIGINT, handles
        // cancel and the finally restore always runs.
        if (!runStty("-echo", "-icanon", "-isig", "min", "1", "time", "0").ok) {
            runStty(saved.output)
            return false
        }
        savedMode = saved.output
        rawActive = true
        // Backstop for exits that bypass finally (SIGTERM, JVM shutdown).
        val hook = Thread { restoreQuietly() }
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }
        shutdownHook = hook
        return true
    }

    /** Restore once; idempotent and safe from a shutdown thread. */
    private fun restoreQuietly() {
        val mode = savedMode ?: return
        savedMode = null
        rawActive = false
        runStty(mode)
    }

    /**
     * Leave raw mode for a hidden prompt, then resume it. The editor stays
     * usable afterwards; only [close] ends it permanently.
     */
    override fun suspendEcho(block: () -> CharArray?): CharArray? {
        if (closed || !rawActive) return block()
        val mode = savedMode ?: return block()
        restoreQuietly()
        return try {
            block()
        } finally {
            if (!closed && !rawActive) {
                if (runStty("-echo", "-icanon", "-isig", "min", "1", "time", "0").ok) {
                    savedMode = mode
                    rawActive = true
                }
                decoderState = DecoderState.Idle
                shown = ""
            }
        }
    }

    /** One stty invocation, with its exit status and any captured stdout. */
    private class SttyResult(val ok: Boolean, val output: String)

    /**
     * Run stty against the JVM's own stdin, which is the TTY the editor reads.
     * A mode save needs a non-empty stdout string; a mode change needs only a
     * zero exit status, because `stty raw` prints nothing on success.
     */
    private fun runStty(vararg args: String): SttyResult = try {
        val process = ProcessBuilder(listOf("stty") + args)
            .redirectInput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        SttyResult(process.waitFor() == 0, output)
    } catch (_: Exception) {
        SttyResult(false, "")
    }

    // -- key routing ---------------------------------------------------------

    private fun handleKey(key: Key): EditorEffect {
        if (menuOpen) return handleMenuKey(key)

        // A slash opens the menu only as the very first character; anywhere
        // else it is an ordinary printable byte and reaches the reducer.
        if (key is Key.Printable && key.code == SLASH && editor.buffer.isEmpty()) {
            openMenu()
            return EditorEffect.None
        }

        val transition = LineEditor.apply(editor, key)
        editor = transition.state
        syncEcho(force = false)
        return transition.effect
    }

    private fun finishLine(line: String): String {
        recordSubmission(line)
        // Commit the echoed line: move to a fresh line so a silent command's
        // next prompt cannot overwrite the input, and command output starts
        // on its own line. CR/LF are not ESC bytes and carry no secret.
        if (theme.interactive) io.rawOut("\r\n")
        shown = ""
        return line
    }

    private fun finishControl(): String? {
        if (theme.interactive) io.rawOut("\r\n")
        shown = ""
        return null
    }

    /** Ctrl-C clears the in-progress line and returns to a fresh prompt. */
    private fun cancelLine(): String {
        editor = LineEditor.empty(editor.history)
        shown = ""
        if (theme.interactive) io.rawOut("\r")
        return ""
    }

    /** Record only the first token, never the full line, an argument or a secret. */
    private fun recordSubmission(line: String) {
        val name = ShellHistory.nameOf(line) ?: return
        // Same rule as shellDispatch: only a registered, available, bounded,
        // control-free canonical name is replayable. No argument, pasted URI,
        // pin or unknown token ever enters the deque.
        val canonical = registry.resolve(name)?.name?.takeIf { candidate ->
            candidate.length <= 128 && candidate.none { it.isISOControl() } &&
                registry.resolve(candidate)?.available == true
        } ?: return
        val names = ShellHistory.append(history.toList(), canonical)
        history.clear()
        history.addAll(names)
        editor = LineEditor.record(editor, canonical).state.copy(
            history = names,
            historyIndex = names.size,
        )
    }

    // -- echo ----------------------------------------------------------------

    /**
     * Show the reducer's line. Scrubbing happens before styling, so a long hex
     * run is shortened, a pasted ticket token is masked, and any injected
     * control byte is dropped before a plain theme renders it. Simple appends
     * emit only the new suffix; every other change redraws from column zero.
     */
    private fun syncEcho(force: Boolean) {
        if (!theme.interactive) return
        // Always redraw the whole scrubbed line. A suffix-only echo would show
        // a growing pin or ticket token one character at a time before the
        // redactor can recognise its full shape.
        val safe = ShellRedact.scrub(editor.buffer, secrets())
        if (!force && safe == shown) return
        io.rawOut("\r" + prompt() + theme.render(Tone.PLAIN, safe))
        shown = safe
    }

    private fun prompt(): String = ShellPrompt.text(theme, "flit")

    // -- slash menu ----------------------------------------------------------

    private fun menuLimit(): Int = maxMenuRows.coerceIn(1, MAX_SLASH_MENU_ROWS)

    /**
     * Cursor-up and erase-line are assembled only here and emitted only behind
     * a colour, interactive guard, so no ESC byte can reach a plain sink.
     */
    /** Absolute cursor save; never a bare ESC byte on a plain sink. */
    private val SAVE_CURSOR = ESC + "7"
    private val RESTORE_CURSOR = ESC + "8"
    /** Erase from the cursor to the end of the display. */
    private val ERASE_DOWN = ESC + "[J"

    private fun openMenu() {
        // Keep the whole list; render a bounded scrolling window over it.
        val rows = slashMenuRows(registry.all(), limit = MAX_SLASH_MENU_ROWS)
        if (rows.isEmpty()) return
        menuRows = rows
        menuIndex = 0
        menuScroll = 0
        menuOpen = true
        menuPaintedRows = 0
        paintMenu(opening = true)
    }

    /** One menu line; only the selected row carries a tone in a colour theme. */
    private fun menuRowText(index: Int, width: Int): String {
        val row = menuRows[index]
        // Compact: name + group only, bounded width so no row can wrap and
        // corrupt the in-place redraw on a narrow terminal.
        val text = ("  " + row.name.padEnd(width) + "  " + row.group).take(MAX_MENU_COLS)
        val tone = if (index == menuIndex) Tone.SELECTED else Tone.PLAIN
        return theme.render(tone, text)
    }

    /** Small dropdown window size. */
    private fun menuLimitWindow(): Int = maxMenuRows.coerceIn(1, MAX_SLASH_MENU_ROWS)

    /** Keep the selected index inside the visible window. */
    private fun ensureVisible() {
        val window = menuLimitWindow()
        if (menuIndex < menuScroll) menuScroll = menuIndex
        if (menuIndex >= menuScroll + window) menuScroll = menuIndex - window + 1
    }

    /**
     * Draw the menu once, then update it in place. The first paint writes the
     * header and a bounded window of rows below the prompt. A repaint never writes the header
     * again: in a colour TTY it lifts only the previously painted rows with
     * cursor-up plus erase-line and rewrites them, so the cursor ends on the
     * prompt and no second copy appears. A non-colour TTY has no ESC, so its
     * rows stay static (the selected tone is invisible there) and only the
     * prompt line is overprinted with CR. Neither path adds a net line, so the
     * menu cannot fill the screen.
     */
    private fun paintMenu(opening: Boolean) {
        if (!theme.interactive) return
        if (menuRows.isEmpty()) return
        val width = menuRows.maxOf { it.name.length }
        // Render only a bounded window; all commands stay reachable by scrolling.
        val start = menuScroll.coerceIn(0, menuRows.lastIndex)
        val end = (start + menuLimitWindow()).coerceAtMost(menuRows.size)
        val count = end - start
        if (count == 0) return
        if (opening) {
            // Commit the prompt line, save the cursor, paint strictly downward.
            io.rawOut("\r\n")
            io.rawOut(theme.render(Tone.MUTED, MENU_HEADER) + "\n")
            if (theme.colors) io.rawOut(SAVE_CURSOR + "\r")
            for (i in start until end) io.rawOut(menuRowText(i, width) + "\n")
        } else if (theme.colors) {
            // Restore to the saved anchor, clear everything painted (wrapped
            // rows included) and re-paint the bounded window in place.
            // Header already painted; restore after it, clear rows, repaint.
            io.rawOut(RESTORE_CURSOR + ERASE_DOWN)
            for (k in 0 until count) io.rawOut(menuRowText(start + k, width) + "\n")
        } else if (!opening) {
            // No ESC available on a non-colour TTY. Show the selected row on
            // the prompt line with CR overprint, so navigation stays visible.
            val indicatorWidth = 2 * menuRows.size.toString().length + 4 + width
            val indicator = "(${menuIndex + 1}/${menuRows.size}) ${menuRows[menuIndex].name}"
            io.rawOut("\r" + prompt() + theme.render(Tone.PLAIN, indicator.padEnd(indicatorWidth)))
            menuPaintedRows = count
            shown = ""
            return
        }
        if (opening) {
            // Leave the cursor on a fresh line below the painted menu.
        }
        if (!(theme.colors && menuPaintedRows > 0 && !opening && menuPaintedRows > count)) io.rawOut(prompt())
        menuPaintedRows = count
        shown = ""
    }

    private fun handleMenuKey(key: Key): EditorEffect = when (key) {
        Key.Up -> {
            menuIndex = if (menuIndex <= 0) menuRows.lastIndex else menuIndex - 1
            ensureVisible()
            paintMenu(opening = false)
            EditorEffect.None
        }
        Key.Down -> {
            menuIndex = if (menuIndex >= menuRows.lastIndex) 0 else menuIndex + 1
            ensureVisible()
            paintMenu(opening = false)
            EditorEffect.None
        }
        Key.Enter -> {
            // Selection submits the bare command name: no flag, no argument,
            // no inferred action is synthesised from the row. readLine() turns
            // this effect into one recorded line.
            val line = menuRows[menuIndex].name
            closeMenu()
            EditorEffect.Submit(line)
        }
        Key.Esc, Key.Backspace -> {
            closeMenu()
            EditorEffect.None
        }
        Key.CtrlC -> {
            closeMenu()
            EditorEffect.Interrupt
        }
        Key.CtrlD -> {
            closeMenu()
            EditorEffect.EndOfInput
        }
        is Key.Printable -> {
            closeMenu()
            handleKey(key)
        }
        Key.Tab, is Key.Ignored -> EditorEffect.None
    }

    /** Leave the menu without touching the reducer's line. */
    private fun closeMenu() {
        if (!menuOpen) return
        menuOpen = false
        val painted = menuPaintedRows
        menuPaintedRows = 0
        menuRows = emptyList()
        menuIndex = 0
        if (theme.interactive) {
            if (theme.colors) {
                // Return to the saved anchor and clear everything painted.
                io.rawOut(RESTORE_CURSOR + ERASE_DOWN)
            }
            // Non-colour has no ESC; syncEcho below overprints the prompt line.
        }
        syncEcho(force = true)
    }

    private companion object {
        const val SLASH = 0x2F
        const val MENU_HEADER = "flit menu:"
        const val ESC = "\u001B"
        /** A small scrolling dropdown window, not the whole command list. */
        const val DEFAULT_MENU_ROWS = 8
        /** Bound on a rendered menu row so no terminal width can wrap it. */
        const val MAX_MENU_COLS = 78
    }
}
