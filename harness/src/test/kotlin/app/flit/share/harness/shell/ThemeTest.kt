package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Pure theme decision and rendering: no environment read, no real terminal. */
class ThemeTest {

    private val ttyEnv = TermEnv(
        flitTty = null,
        noColor = null,
        term = "xterm-256color",
        fd1Target = "/dev/pts/3",
        consoleAttached = true,
    )

    @Test
    fun `plain theme keeps printable text identical and strips hostile control bytes`() {
        assertFalse(Theme.PLAIN.colors)
        assertFalse(Theme.PLAIN.interactive)
        // Ordinary text, including whitespace, stays byte-identical for every tone.
        val printable = listOf("", "  ", "status ok", "a\tb", "line 1\nline 2")
        for (tone in Tone.values()) {
            for (text in printable) {
                val rendered = Theme.PLAIN.render(tone, text)
                assertEquals(text, rendered, "ordinary text changed for $tone")
                assertFalse(rendered.contains('\u001B'), "plain render introduced ESC for $tone")
            }
        }
        // Injected ANSI bytes are removed; the printable payload stays in order.
        val hostile = "a\u0000\u0007\u001B[31mb"
        for (tone in Tone.values()) {
            val rendered = Theme.PLAIN.render(tone, hostile)
            assertEquals("a[31mb", rendered, "control bytes survived for $tone")
            assertFalse(rendered.contains('\u001B'), "plain render emitted injected ESC for $tone")
        }
    }

    @Test
    fun `plain render removes c0 c1 and del but preserves tab and newline`() {
        val hostile = "a\u001B]0;title\u0007b\rc\td\re\nf\u007Fg\u0080h\u009Fi"
        val expected = "a]0;titlebc\tde\nfghi"
        for (tone in Tone.values()) {
            val rendered = Theme.PLAIN.render(tone, hostile)
            assertEquals(expected, rendered, "unexpected plain rendering for $tone")
            assertFalse(rendered.contains('\u001B'))
            assertTrue(rendered.none { ch -> ch != '\t' && ch != '\n' && ch.isISOControl() })
        }
        assertEquals("a\tb\nc", Theme.PLAIN.render(Tone.PLAIN, "a\tb\r\nc"))
    }

    @Test
    fun `decide fails closed when fd1 probe is absent and flit tty is unset`() {
        val noProbe = ttyEnv.copy(fd1Target = null, flitTty = null)
        assertSame(Theme.PLAIN, Theme.decide(noProbe))
        // A console object and a colour-capable TERM do not rescue a piped stdout.
        assertTrue(noProbe.consoleAttached)
        assertEquals("xterm-256color", noProbe.term)
    }

    @Test
    fun `decide fails closed for non tty fd targets and explicit negative flit tty`() {
        for (target in listOf("pipe:[12345]", "/tmp/flit-out.log", "socket:[7]", "")) {
            assertSame(Theme.PLAIN, Theme.decide(ttyEnv.copy(fd1Target = target, flitTty = null)))
        }
        for (flag in listOf("0", "false", "no", "off", "", "  ")) {
            // A present FLIT_TTY is authoritative, even when it says "no".
            assertSame(Theme.PLAIN, Theme.decide(ttyEnv.copy(flitTty = flag)))
        }
    }

    @Test
    fun `tty signals grant interactivity through flag or fd target`() {
        assertEquals(Theme(true, true), Theme.decide(ttyEnv.copy(flitTty = "1", fd1Target = null)))
        assertEquals(Theme(true, true), Theme.decide(ttyEnv.copy(flitTty = "true")))
        for (target in listOf("/dev/pts/0", "/dev/tty1", "/dev/ttyUSB0", "/dev/console")) {
            assertEquals(Theme(true, true), Theme.decide(ttyEnv.copy(fd1Target = target)))
        }
    }

    @Test
    fun `no color disables color even when set to zero`() {
        for (value in listOf("1", "0", "true", "false", "yes")) {
            val theme = Theme.decide(ttyEnv.copy(noColor = value))
            assertTrue(theme.interactive, "NO_COLOR must not disable selection")
            assertFalse(theme.colors, "NO_COLOR=$value must disable colour")
            assertFalse(theme.render(Tone.ERROR, "problem").contains('\u001B'))
        }
        for (value in listOf(null, "")) {
            assertTrue(Theme.decide(ttyEnv.copy(noColor = value)).colors)
        }
    }

    @Test
    fun `term gate disables color for dumb unknown and unset terms`() {
        for (term in listOf(null, "", "dumb", "unknown", "xterm-madeup")) {
            val theme = Theme.decide(ttyEnv.copy(term = term))
            assertTrue(theme.interactive)
            assertFalse(theme.colors, "TERM=$term must disable colour")
            assertFalse(theme.render(Tone.SUCCESS, "ok").contains('\u001B'))
        }
        for (term in listOf("xterm", "xterm-256color", "screen-256color", "tmux", "linux")) {
            assertTrue(Theme.decide(ttyEnv.copy(term = term)).colors, "TERM=$term is known")
        }
    }

    @Test
    fun `colored render uses only 16 color sgr codes and a reset`() {
        val theme = Theme(colors = true, interactive = true)
        val allowed = (listOf("0", "1", "2", "22", "39", "49") +
            (30..37).map(Int::toString) + (40..47).map(Int::toString) +
            (90..97).map(Int::toString) + (100..107).map(Int::toString)).toSet()
        val sgr = Regex("\u001B\\[([0-9;]*)m")
        val outputs = mutableSetOf<String>()
        for (tone in Tone.values()) {
            val rendered = theme.render(tone, "ready")
            if (tone == Tone.PLAIN) {
                assertEquals("ready", rendered)
                continue
            }
            assertTrue(rendered.startsWith("\u001B["), "$tone missing SGR prefix")
            assertTrue(rendered.endsWith("\u001B[0m"), "$tone missing SGR reset")
            assertTrue(rendered.contains("ready"))
            val codes = sgr.findAll(rendered).map { it.groupValues[1] }.toList()
            assertEquals(2, codes.size, "$tone must have exactly one prefix and one reset")
            assertEquals("0", codes[1])
            for (token in codes[0].split(';')) {
                assertTrue(token in allowed, "$tone used non-16-colour SGR token $token")
            }
            outputs.add(rendered)
        }
        assertEquals(Tone.values().size - 1, outputs.size, "each non-plain tone must be distinct")
    }

    @Test
    fun `render keeps blank and overlong input intact`() {
        val theme = Theme(colors = true, interactive = true)
        assertEquals("", theme.render(Tone.ERROR, ""))
        assertEquals("plain", theme.render(Tone.PLAIN, "plain"))
        assertFalse(theme.render(Tone.PLAIN, "plain").contains('\u001B'))
        val long = "x".repeat(10_000)
        assertEquals(long, Theme.PLAIN.render(Tone.ERROR, long))
        assertTrue(theme.render(Tone.ERROR, long).contains(long))
    }
}
