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
                    EditorEffect.Interrupt -> return finishControl()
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
        if (!rawActive) return
        val mode = savedMode
        savedMode = null
        rawActive = false
        if (mode != null) runStty(mode)
    }

    // -- terminal mode -------------------------------------------------------

    /** Save and enter raw mode. Returns false without leaving the TTY altered. */
    private fun enterRawMode(): Boolean {
        val saved = runStty("-g")
        if (!saved.ok || saved.output.isBlank()) return false
        // cbreak, not `raw`: `raw` clears OPOST/ONLCR so println() stops
        // advancing lines and the menu collapses into one wrapped row.
        if (!runStty("-echo", "-icanon", "min", "1", "time", "0").ok) {
            // Best-effort undo of a partial setup before falling back.
            runStty(saved.output)
            return false
        }
        savedMode = saved.output
        rawActive = true
        return true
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

    /** Record only the first token, never the full line, an argument or a secret. */
    private fun recordSubmission(line: String) {
        val name = ShellHistory.nameOf(line) ?: return
        val names = ShellHistory.append(history.toList(), name)
        history.clear()
        history.addAll(names)
        // The reducer's own view is updated too, then re-synced to the bounded
        // list so Up cannot walk past the oldest remembered name.
        editor = LineEditor.record(editor, name).state.copy(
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
        val safe = ShellRedact.scrub(editor.buffer, emptyList())
        if (!force && safe == shown) return
        if (!force && safe.startsWith(shown) && safe.length > shown.length &&
            editor.cursor == editor.buffer.length
        ) {
            io.rawOut(theme.render(Tone.PLAIN, safe.substring(shown.length)))
        } else {
            io.rawOut("\r" + prompt() + theme.render(Tone.PLAIN, safe))
        }
        shown = safe
    }

    private fun prompt(): String = ShellPrompt.text(theme, "flit")

    // -- slash menu ----------------------------------------------------------

    private fun menuLimit(): Int = maxMenuRows.coerceIn(1, MAX_SLASH_MENU_ROWS)

    /**
     * Cursor-up and erase-line are assembled only here and emitted only behind
     * a colour, interactive guard, so no ESC byte can reach a plain sink.
     */
    private fun cursorUp(rows: Int): String = "$ESC[${rows}A"
    private fun eraseLine(): String = ESC + "[2K"

    private fun openMenu() {
        val rows = slashMenuRows(registry.all(), limit = menuLimit())
        if (rows.isEmpty()) return
        menuRows = rows
        menuIndex = 0
        menuOpen = true
        menuPaintedRows = 0
        paintMenu(opening = true)
    }

    /** One menu line; only the selected row carries a tone in a colour theme. */
    private fun menuRowText(index: Int, width: Int): String {
        val row = menuRows[index]
        val text = "  " + row.name.padEnd(width) + "  " + row.group + "  " + row.helpLine
        val tone = if (index == menuIndex) Tone.SELECTED else Tone.PLAIN
        return theme.render(tone, text)
    }

    /**
     * Draw the menu once, then update it in place. The first paint writes the
     * header and every row below the prompt. A repaint never writes the header
     * again: in a colour TTY it lifts only the previously painted rows with
     * cursor-up plus erase-line and rewrites them, so the cursor ends on the
     * prompt and no second copy appears. A non-colour TTY has no ESC, so its
     * rows stay static (the selected tone is invisible there) and only the
     * prompt line is overprinted with CR. Neither path adds a net line, so the
     * menu cannot fill the screen.
     */
    private fun paintMenu(opening: Boolean) {
        if (!theme.interactive) return
        val count = menuRows.size
        if (count == 0) return
        val width = menuRows.maxOf { it.name.length }
        if (opening) {
            io.rawOut("\r\n")
            io.rawOut(theme.render(Tone.MUTED, MENU_HEADER) + "\n")
            for (i in 0 until count) io.rawOut(menuRowText(i, width) + "\n")
        } else if (theme.colors && menuPaintedRows > 0) {
            // Cursor sits on the prompt line; lift to the first painted row.
            io.rawOut(cursorUp(menuPaintedRows) + "\r")
            for (i in 0 until menuPaintedRows) {
                io.rawOut(eraseLine() + menuRowText(i, width) + "\n")
            }
        } else {
            // Non-colour: no cursor-up escape. Overprint the prompt line only.
            io.rawOut("\r")
        }
        io.rawOut(prompt())
        menuPaintedRows = count
        shown = ""
    }

    private fun handleMenuKey(key: Key): EditorEffect = when (key) {
        Key.Up -> {
            menuIndex = if (menuIndex <= 0) menuRows.lastIndex else menuIndex - 1
            paintMenu(opening = false)
            EditorEffect.None
        }
        Key.Down -> {
            menuIndex = if (menuIndex >= menuRows.lastIndex) 0 else menuIndex + 1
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
        if (theme.interactive && painted > 0) {
            if (theme.colors) {
                // Lift header and painted rows, erase them, then go back to the
                // original prompt line; syncEcho re-echoes prompt and buffer.
                io.rawOut(cursorUp(painted + 1) + "\r")
                repeat(painted + 1) { io.rawOut(eraseLine() + "\n") }
                io.rawOut(eraseLine())
                io.rawOut(cursorUp(painted + 2))
            }
            // Non-colour has no ESC; syncEcho below overprints the prompt line.
        }
        syncEcho(force = true)
    }

    private companion object {
        const val SLASH = 0x2F
        const val MENU_HEADER = "flit menu:"
        const val ESC = "\u001B"
        /** A small dropdown, not a wall of commands. */
        const val DEFAULT_MENU_ROWS = 8
    }
}
