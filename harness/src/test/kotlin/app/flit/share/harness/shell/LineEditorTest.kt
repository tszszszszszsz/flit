package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Pure line reducer: no terminal, no input stream, no output sink. */
class LineEditorTest {

    private fun state(
        text: String = "",
        history: List<String> = emptyList(),
        cursor: Int = text.length,
        historyIndex: Int = history.size,
        draft: String = "",
    ): EditorState = EditorState(text, cursor, history, historyIndex, draft)

    private fun type(state: EditorState, text: String): EditorState =
        text.fold(state) { current, c -> LineEditor.apply(current, Key.Printable(c.code)).state }

    @Test
    fun `empty starts with a blank line and the draft selected`() {
        val s = LineEditor.empty(listOf("one", "two"))
        assertEquals("", s.buffer)
        assertEquals(0, s.cursor)
        assertEquals(listOf("one", "two"), s.history)
        assertEquals(2, s.historyIndex)
        assertEquals("", s.draft)
        assertEquals(0, LineEditor.empty().history.size)
        assertEquals(MAX_LINE_LENGTH, LineEditor.MAX_LINE_LENGTH)
    }

    @Test
    fun `printable keys insert in sequence at the cursor`() {
        var s = LineEditor.empty()
        for (c in "hello") {
            val t = LineEditor.apply(s, Key.Printable(c.code))
            assertEquals(EditorEffect.None, t.effect)
            s = t.state
        }
        assertEquals("hello", s.buffer)
        assertEquals(5, s.cursor)
    }

    @Test
    fun `printable key inserts in the middle and shifts the suffix`() {
        val s = type(LineEditor.empty(), "ac")
        val t = LineEditor.apply(state("ac", cursor = 1), Key.Printable('b'.code))
        assertEquals("abc", t.state.buffer)
        assertEquals(2, t.state.cursor)
        assertEquals("ac", s.buffer, "the input state must not change")
    }

    @Test
    fun `backspace removes the character before the cursor and clamps at zero`() {
        val typed = type(LineEditor.empty(), "abc")
        val once = LineEditor.apply(typed, Key.Backspace)
        assertEquals("ab", once.state.buffer)
        assertEquals(2, once.state.cursor)
        val atStart = state("abc", cursor = 0)
        val refused = LineEditor.apply(atStart, Key.Backspace)
        assertSame(atStart, refused.state)
        assertEquals(EditorEffect.None, refused.effect)
        val onEmpty = LineEditor.apply(LineEditor.empty(), Key.Backspace)
        assertSame(onEmpty.state, LineEditor.apply(onEmpty.state, Key.Backspace).state)
    }

    @Test
    fun `insertion that would pass the cap is refused`() {
        var s = LineEditor.empty()
        repeat(MAX_LINE_LENGTH) { s = LineEditor.apply(s, Key.Printable('a'.code)).state }
        assertEquals(MAX_LINE_LENGTH, s.buffer.length)
        val refused = LineEditor.apply(s, Key.Printable('b'.code))
        assertSame(s, refused.state)
        assertEquals(EditorEffect.None, refused.effect)
        val full = state("x".repeat(MAX_LINE_LENGTH), cursor = 3)
        assertSame(full, LineEditor.apply(full, Key.Printable('y'.code)).state)
    }

    @Test
    fun `enter submits the pre-reset line and clears the editor`() {
        val s = type(LineEditor.empty(listOf("old")), "help me")
        val t = LineEditor.apply(s, Key.Enter)
        assertEquals(EditorEffect.Submit("help me"), t.effect)
        assertEquals("", t.state.buffer)
        assertEquals(0, t.state.cursor)
        assertEquals(listOf("old"), t.state.history)
        assertEquals(t.state.history.size, t.state.historyIndex)
        assertEquals("", t.state.draft)
        assertEquals("help me", s.buffer)
    }

    @Test
    fun `enter on a blank line submits an empty line`() {
        val t = LineEditor.apply(LineEditor.empty(), Key.Enter)
        assertEquals(EditorEffect.Submit(""), t.effect)
        assertEquals("", t.state.buffer)
        assertEquals(0, t.state.historyIndex)
    }

    @Test
    fun `up saves the draft and walks from newest to oldest`() {
        val s = type(LineEditor.empty(listOf("one", "two", "three")), "draft")
        val first = LineEditor.apply(s, Key.Up)
        assertEquals("three", first.state.buffer)
        assertEquals(5, first.state.cursor)
        assertEquals(2, first.state.historyIndex)
        assertEquals("draft", first.state.draft)
        val second = LineEditor.apply(first.state, Key.Up)
        assertEquals("two", second.state.buffer)
        val oldest = LineEditor.apply(second.state, Key.Up)
        assertEquals("one", oldest.state.buffer)
        assertEquals(0, oldest.state.historyIndex)
        val clamped = LineEditor.apply(oldest.state, Key.Up)
        assertSame(oldest.state, clamped.state)
        assertEquals(EditorEffect.None, clamped.effect)
    }

    @Test
    fun `down walks toward the draft and clamps there`() {
        var s = LineEditor.empty(listOf("one", "two", "three"))
        repeat(3) { s = LineEditor.apply(s, Key.Up).state }
        assertEquals("one", s.buffer)
        val first = LineEditor.apply(s, Key.Down).state
        assertEquals("two", first.buffer)
        assertEquals(1, first.historyIndex)
        val second = LineEditor.apply(first, Key.Down).state
        assertEquals("three", second.buffer)
        val draft = LineEditor.apply(second, Key.Down).state
        assertEquals("", draft.buffer)
        assertEquals(0, draft.cursor)
        assertEquals(3, draft.historyIndex)
        assertSame(draft, LineEditor.apply(draft, Key.Down).state)
    }

    @Test
    fun `up with no history leaves the line untouched`() {
        val s = type(LineEditor.empty(), "only draft")
        val t = LineEditor.apply(s, Key.Up)
        assertSame(s, t.state)
        assertEquals(EditorEffect.None, t.effect)
    }

    @Test
    fun `editing a recalled line changes neither history nor the draft`() {
        val history = listOf("one", "two")
        val up = LineEditor.apply(type(LineEditor.empty(history), "mine"), Key.Up).state
        assertEquals("two", up.buffer)
        val edited = type(up, "!")
        assertEquals("two!", edited.buffer)
        assertEquals(4, edited.cursor)
        assertEquals(history, edited.history)
        assertEquals("mine", edited.draft)
        val back = LineEditor.apply(edited, Key.Down).state
        assertEquals("mine", back.buffer)
        assertEquals("mine", back.draft)
    }

    @Test
    fun `a draft saved again after returning from history is the edited one`() {
        var s = type(LineEditor.empty(listOf("one", "two")), "mine")
        s = LineEditor.apply(s, Key.Up).state
        s = LineEditor.apply(s, Key.Down).state
        assertEquals("mine", s.buffer)
        s = type(s, " changed")
        val up = LineEditor.apply(s, Key.Up).state
        assertEquals("two", up.buffer)
        assertEquals("mine changed", up.draft)
    }

    @Test
    fun `ctrl c interrupts without changing the state`() {
        val s = type(LineEditor.empty(), "partial")
        val t = LineEditor.apply(s, Key.CtrlC)
        assertSame(s, t.state)
        assertEquals(EditorEffect.Interrupt, t.effect)
    }

    @Test
    fun `ctrl d ends only on an empty line`() {
        val empty = LineEditor.empty()
        val end = LineEditor.apply(empty, Key.CtrlD)
        assertSame(empty, end.state)
        assertEquals(EditorEffect.EndOfInput, end.effect)
        val typed = type(empty, "x")
        val refused = LineEditor.apply(typed, Key.CtrlD)
        assertSame(typed, refused.state)
        assertEquals(EditorEffect.None, refused.effect)
        val blanked = LineEditor.apply(typed, Key.Enter).state
        assertEquals(EditorEffect.EndOfInput, LineEditor.apply(blanked, Key.CtrlD).effect)
    }

    @Test
    fun `tab esc and ignored keys are no-ops`() {
        val s = type(LineEditor.empty(), "line")
        for (key in listOf(Key.Tab, Key.Esc, Key.Ignored(7), Key.Ignored(0))) {
            val t = LineEditor.apply(s, key)
            assertSame(s, t.state)
            assertEquals(EditorEffect.None, t.effect)
        }
    }

    @Test
    fun `record appends the name and keeps the draft index in sync`() {
        val entered = LineEditor.apply(type(LineEditor.empty(), "help"), Key.Enter).state
        val t = LineEditor.record(entered, "help")
        assertEquals(EditorEffect.None, t.effect)
        assertEquals(listOf("help"), t.state.history)
        assertEquals(1, t.state.historyIndex)
        assertEquals("", t.state.buffer)
        val up = LineEditor.apply(t.state, Key.Up).state
        assertEquals("help", up.buffer)
    }

    @Test
    fun `record ignores a blank name`() {
        val s = LineEditor.empty(listOf("one"))
        val t = LineEditor.record(s, "   ")
        assertEquals(listOf("one"), t.state.history)
        assertEquals(1, t.state.historyIndex)
        assertEquals(s.history, t.state.history)
    }

    @Test
    fun `record while browsing keeps the selected entry and its index`() {
        val s = LineEditor.empty(listOf("one"))
        val up = LineEditor.apply(s, Key.Up).state
        val t = LineEditor.record(up, "two")
        assertEquals(listOf("one", "two"), t.state.history)
        assertEquals(0, t.state.historyIndex)
        assertEquals("one", t.state.buffer)
        assertEquals("", t.state.draft)
        val second = LineEditor.apply(t.state, Key.Down).state
        assertEquals("two", second.buffer)
        val draft = LineEditor.apply(second, Key.Down).state
        assertEquals("", draft.buffer)
    }

    @Test
    fun `empty copies the supplied history and transitions leave inputs alone`() {
        val supplied = mutableListOf("one")
        val s = LineEditor.empty(supplied)
        supplied.add("two")
        assertEquals(listOf("one"), s.history)
        val typed = LineEditor.apply(s, Key.Printable('x'.code))
        assertEquals("", s.buffer)
        assertEquals(0, s.cursor)
        assertEquals(listOf("one"), s.history)
        val recorded = LineEditor.record(s, "cmd")
        assertEquals(listOf("one"), s.history)
        assertEquals(listOf("one", "cmd"), recorded.state.history)
    }

    @Test
    fun `a supplementary code point is one insertion and one backspace`() {
        val t = LineEditor.apply(LineEditor.empty(), Key.Printable(0x1F600))
        assertEquals("\uD83D\uDE00", t.state.buffer)
        assertEquals(2, t.state.cursor)
        val back = LineEditor.apply(t.state, Key.Backspace)
        assertEquals("", back.state.buffer)
        assertEquals(0, back.state.cursor)
        assertTrue(Character.isValidCodePoint(0x1F600))
    }

    @Test
    fun `submit then record leaves the editor ready for the next line`() {
        var s = LineEditor.empty()
        s = type(s, "status")
        val submitted = LineEditor.apply(s, Key.Enter)
        assertEquals(EditorEffect.Submit("status"), submitted.effect)
        s = LineEditor.record(submitted.state, "status").state
        assertEquals("", s.buffer)
        assertEquals(listOf("status"), s.history)
        s = LineEditor.apply(s, Key.Up).state
        assertEquals("status", s.buffer)
        assertEquals(0, s.historyIndex)
    }
}
