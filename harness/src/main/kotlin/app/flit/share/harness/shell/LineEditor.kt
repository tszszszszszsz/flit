package app.flit.share.harness.shell

/**
 * Result of applying one key to a line. [Submit] carries the line as it was
 * before Enter cleared the editor; the other effects carry no data.
 */
sealed interface EditorEffect {
    data object None : EditorEffect
    data class Submit(val line: String) : EditorEffect
    data object Interrupt : EditorEffect
    data object EndOfInput : EditorEffect
}

/**
 * Immutable state of one line under edit.
 *
 * [history] is oldest first, so the newest entry is at `history.lastIndex`.
 * [historyIndex] is `history.size` while the live line is the draft; values in
 * `0 until history.size` point at the history entry shown in [buffer]. [draft]
 * holds the line to restore when Down walks back out of history.
 */
data class EditorState(
    val buffer: String,
    val cursor: Int,
    val history: List<String>,
    val historyIndex: Int,
    val draft: String,
)

/** A pure state change paired with the effect the caller must carry out. */
data class Transition(val state: EditorState, val effect: EditorEffect)

/** Hard cap on the number of characters in an edited line. */
const val MAX_LINE_LENGTH: Int = 4096

/**
 * Pure reducer over [Key]. Nothing here reads a terminal, a clock, a file or a
 * socket: every key maps to one [Transition] and no input state is mutated.
 */
object LineEditor {

    /** Alias for the package-level cap, for callers using `LineEditor.MAX_LINE_LENGTH`. */
    const val MAX_LINE_LENGTH: Int = app.flit.share.harness.shell.MAX_LINE_LENGTH

    /** State before any key: empty line, empty draft, history index at the draft. */
    fun empty(history: List<String> = emptyList()): EditorState =
        EditorState(
            buffer = "",
            cursor = 0,
            history = history.toList(),
            historyIndex = history.size,
            draft = "",
        )

    /**
     * Apply one decoded key. Insert and backspace act at [EditorState.cursor];
     * insertion that would pass [MAX_LINE_LENGTH] is refused. Up saves the live
     * line as the draft on first entry and walks newest to oldest; Down walks
     * back toward the draft and clamps there. Ctrl-C and Ctrl-D produce effects,
     * with Ctrl-D taking effect only on an empty line. Tab, Esc and ignored keys
     * leave the state untouched.
     */
    fun apply(state: EditorState, key: Key): Transition = when (key) {
        is Key.Printable -> insert(state, key.code)
        Key.Backspace -> backspace(state)
        Key.Enter -> Transition(blank(state.history), EditorEffect.Submit(state.buffer))
        Key.Up -> up(state)
        Key.Down -> down(state)
        Key.CtrlC -> Transition(state, EditorEffect.Interrupt)
        Key.CtrlD ->
            if (state.buffer.isEmpty()) Transition(state, EditorEffect.EndOfInput)
            else unchanged(state)
        Key.Tab, Key.Esc, is Key.Ignored -> unchanged(state)
    }

    /**
     * Record a command [name] in history. The list stays oldest first, which is
     * the order the `history` builtin prints. A blank name is not recorded. The
     * line under edit and the draft are left alone; the draft index moves with
     * the grown list so history navigation still starts at the live line.
     */
    fun record(state: EditorState, name: String): Transition {
        val history = if (name.isBlank()) state.history else state.history + name
        val index = if (state.historyIndex >= state.history.size) history.size else state.historyIndex
        return Transition(state.copy(history = history, historyIndex = index), EditorEffect.None)
    }

    private fun unchanged(state: EditorState): Transition = Transition(state, EditorEffect.None)

    private fun blank(history: List<String>): EditorState = EditorState(
        buffer = "",
        cursor = 0,
        history = history,
        historyIndex = history.size,
        draft = "",
    )

    private fun insert(state: EditorState, code: Int): Transition {
        if (!Character.isValidCodePoint(code)) return unchanged(state)
        val text = String(Character.toChars(code))
        if (state.buffer.length + text.length > MAX_LINE_LENGTH) return unchanged(state)
        val next = state.buffer.substring(0, state.cursor) + text + state.buffer.substring(state.cursor)
        return Transition(state.copy(buffer = next, cursor = state.cursor + text.length), EditorEffect.None)
    }

    private fun backspace(state: EditorState): Transition {
        val end = state.cursor
        if (end <= 0 || end > state.buffer.length) return unchanged(state)
        val start = if (end >= 2 &&
            Character.isLowSurrogate(state.buffer[end - 1]) &&
            Character.isHighSurrogate(state.buffer[end - 2])
        ) end - 2 else end - 1
        val next = state.buffer.substring(0, start) + state.buffer.substring(end)
        return Transition(state.copy(buffer = next, cursor = start), EditorEffect.None)
    }

    private fun up(state: EditorState): Transition {
        if (state.history.isEmpty() || state.historyIndex <= 0) return unchanged(state)
        if (state.historyIndex >= state.history.size) {
            val index = state.history.lastIndex
            return Transition(
                state.copy(
                    buffer = state.history[index],
                    cursor = state.history[index].length,
                    historyIndex = index,
                    draft = state.buffer,
                ),
                EditorEffect.None,
            )
        }
        val index = state.historyIndex - 1
        return Transition(
            state.copy(
                buffer = state.history[index],
                cursor = state.history[index].length,
                historyIndex = index,
            ),
            EditorEffect.None,
        )
    }

    private fun down(state: EditorState): Transition {
        if (state.historyIndex >= state.history.size) return unchanged(state)
        val index = state.historyIndex + 1
        val line = if (index == state.history.size) state.draft else state.history[index]
        return Transition(
            state.copy(buffer = line, cursor = line.length, historyIndex = index),
            EditorEffect.None,
        )
    }
}
