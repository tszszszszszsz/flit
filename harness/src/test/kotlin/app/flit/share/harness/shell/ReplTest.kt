package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pure loop, banner and prompt seams: no console, no network, no real secrets. */
class ReplTest {

    private val builtins = CommandRegistry(ShellCommands.builtins())
    private val colored = Theme(colors = true, interactive = true)
    private val interactivePlain = Theme(colors = false, interactive = true)

    /** Records every sink call so output and read/secret access can be asserted. */
    private class Harness(lines: List<String>) {
        val pending = lines.toMutableList()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val raw = mutableListOf<String>()
        var reads = 0
        var secretReads = 0

        val io: ReplIo = ReplIo(
            readLine = {
                reads++
                if (pending.isEmpty()) null else pending.removeAt(0)
            },
            out = { out += it },
            err = { err += it },
            rawOut = { raw += it },
            readSecret = { _ ->
                secretReads++
                charArrayOf('n', 'o', 't', '-', 'a', '-', 's', 'e', 'c', 'r', 'e', 't')
            },
        )
    }

    private fun harness(vararg lines: String) = Harness(lines.toList())

    private fun assertNoEsc(lines: Collection<String>) {
        for (line in lines) assertFalse(line.contains('\u001B'), "ESC byte in non-TTY output: $line")
    }

    @Test
    fun `banner line one names cli help and exit without version or escape`() {
        for (theme in listOf(Theme.PLAIN, interactivePlain, colored)) {
            for (firstRun in listOf(false, true)) {
                val lines = ShellBanner.lines("flit", theme, firstRun)
                assertTrue(lines.isNotEmpty())
                assertTrue(lines[0].contains("flit"))
                assertTrue(lines[0].contains("help"))
                assertTrue(lines[0].contains("exit"))
                assertFalse(lines[0].contains("0.3"))
                assertFalse(lines.any { it.contains("v0.") })
                if (!theme.colors) assertNoEsc(lines)
            }
        }
    }

    @Test
    fun `first run adds one bounded hint and keeps line one stable`() {
        val plain = ShellBanner.lines("flit", Theme.PLAIN, firstRun = false)
        val first = ShellBanner.lines("flit", Theme.PLAIN, firstRun = true)
        assertEquals(1, plain.size)
        assertEquals(2, first.size)
        assertEquals(plain[0], first[0])
        assertTrue(first[1].contains("help"))
        assertNoEsc(first)
    }

    @Test
    fun `banner keeps the cli name literal under color`() {
        val lines = ShellBanner.lines("mycli", colored, firstRun = true)
        assertTrue(lines[0].contains("mycli"))
        assertTrue(lines[0].contains("help"))
        assertTrue(lines[0].contains("exit"))
        assertTrue(lines.any { it.contains('\u001B') })
    }

    @Test
    fun `banner and prompt strip control bytes from injected text`() {
        val hostile = "flit\u001B[31m\u0000"
        for (theme in listOf(Theme.PLAIN, interactivePlain)) {
            val banner = ShellBanner.lines(hostile, theme, firstRun = true)
            assertNoEsc(banner)
            assertTrue(banner[0].contains("flit"))
            assertTrue(banner.none { line -> line.any { c -> c.isISOControl() } })
            val prompt = ShellPrompt.text(theme, hostile)
            assertNoEsc(listOf(prompt))
            assertTrue(prompt.none { c -> c.isISOControl() })
        }
        assertEquals("flit> ", ShellPrompt.text(interactivePlain, "\u001B\u0000"))
    }

    @Test
    fun `prompt exists only when interactive`() {
        assertEquals("", ShellPrompt.text(Theme.PLAIN, "flit"))
        assertEquals("", ShellPrompt.text(Theme(colors = true, interactive = false), "flit"))
        assertEquals("", ShellPrompt.text(Theme.PLAIN, null))
        val plain = ShellPrompt.text(interactivePlain, "flit")
        assertEquals("flit> ", plain)
        assertNoEsc(listOf(plain))
        assertEquals("flit> ", ShellPrompt.text(interactivePlain, null))
        assertEquals("flit> ", ShellPrompt.text(interactivePlain, "   "))
        val styled = ShellPrompt.text(colored, "flit")
        assertTrue(styled.contains("flit>"))
        assertTrue(styled.contains('\u001B'))
        val custom = ShellPrompt.text(interactivePlain, "peer")
        assertEquals("peer> ", custom)
    }

    @Test
    fun `blank comment and over-long lines do not reach dispatch`() {
        var calls = 0
        val h = harness()
        val repl = Repl(builtins, { _, _ -> calls++; 0 }, h.io, Theme.PLAIN)
        for (line in listOf("", "   ", "\t ", "# note", "  # note", "x".repeat(ShellLine.MAX_LINE_LENGTH + 1))) {
            val outcome = repl.step(line)
            assertEquals(ReplOutcome(0, Control.CONTINUE), outcome)
        }
        assertEquals(0, calls)
        assertTrue(h.out.isEmpty())
        assertTrue(h.err.isEmpty())
    }

    @Test
    fun `step passes tokenized quotes and control bytes to dispatch`() {
        val seen = mutableListOf<List<String>>()
        val h = harness()
        val repl = Repl(builtins, { tokens, _ -> seen += tokens; 0 }, h.io, Theme.PLAIN)
        assertEquals(Control.CONTINUE, repl.step("echo 'a b' \"c d\"").control)
        assertEquals(listOf("echo", "a b", "c d"), seen[0])
        repl.step("echo a\u0001b")
        assertEquals(listOf("echo", "a\u0001b"), seen[1])
        repl.step("set secret=no-echo")
        assertEquals(listOf("set", "secret=no-echo"), seen[2])
        assertTrue(h.out.isEmpty(), "step must not echo input")
        assertTrue(h.err.isEmpty())
    }

    @Test
    fun `exit and its aliases stop without dispatch even with an empty registry`() {
        var calls = 0
        val h = harness()
        val repl = Repl(builtins, { _, _ -> calls++; 0 }, h.io, Theme.PLAIN)
        for (line in listOf("exit", "q", "quit", "EXIT")) {
            assertEquals(ReplOutcome(0, Control.EXIT), repl.step(line))
        }
        assertEquals(0, calls)
        val bare = Repl(CommandRegistry(emptyList()), { _, _ -> calls++; 0 }, h.io, Theme.PLAIN)
        assertEquals(ReplOutcome(0, Control.EXIT), bare.step("exit"))
        assertEquals(0, calls)
    }

    @Test
    fun `unknown command keeps the shell alive and dispatch still decides`() {
        val seen = mutableListOf<List<String>>()
        val h = harness()
        val repl = Repl(builtins, { tokens, _ ->
            seen += tokens
            if (tokens[0] == "bogus") 7 else 0
        }, h.io, Theme.PLAIN)
        assertEquals(ReplOutcome(7, Control.CONTINUE), repl.step("bogus arg"))
        assertEquals(7, repl.lastStatus)
        assertEquals(ReplOutcome(0, Control.CONTINUE), repl.step("help"))
        assertEquals(0, repl.lastStatus)
        assertEquals(listOf(listOf("bogus", "arg"), listOf("help")), seen)
        assertEquals(Control.CONTINUE, repl.step("still-here").control)
    }

    @Test
    fun `nonzero dispatch status is recorded without ending the session`() {
        val h = harness()
        var calls = 0
        val repl = Repl(builtins, { _, _ -> calls++; 5 }, h.io, Theme.PLAIN)
        assertEquals(ReplOutcome(5, Control.CONTINUE), repl.step("status"))
        assertEquals(5, repl.lastStatus)
        assertEquals(ReplOutcome(5, Control.CONTINUE), repl.step("   "))
        assertEquals(Control.CONTINUE, repl.step("clear").control)
        assertEquals(2, calls) // the blank line is not dispatched
        assertTrue(h.err.isEmpty())
    }

    @Test
    fun `thrown dispatch failure logs a fixed message without echoing secrets`() {
        val h = harness()
        var calls = 0
        val marker = "TOP-SECRET-MARKER"
        val repl = Repl(builtins, { tokens, io ->
            calls++
            io.out("dispatched ${tokens[0]}")
            throw IllegalStateException("$marker in ${tokens.joinToString(" ")}")
        }, h.io, Theme.PLAIN)
        assertEquals(ReplOutcome(1, Control.CONTINUE), repl.step("set $marker"))
        assertEquals(1, repl.lastStatus)
        assertEquals(1, calls)
        assertEquals(listOf("command failed"), h.err)
        assertFalse(h.out.any { it.contains(marker) })
        assertFalse(h.err.any { it.contains(marker) })
        assertNoEsc(h.out + h.err)
        // The shell is still usable after a failure.
        assertEquals(Control.CONTINUE, repl.step("help").control)
        assertEquals(2, calls)
    }

    @Test
    fun `an assertion error from dispatch is contained without echoing its text`() {
        val h = harness()
        val marker = "MARKER-DO-NOT-ECHO"
        val repl = Repl(builtins, { _, _ -> throw AssertionError(marker) }, h.io, Theme.PLAIN)
        assertEquals(ReplOutcome(1, Control.CONTINUE), repl.step("run"))
        assertEquals(listOf("command failed"), h.err)
        assertFalse(h.err.any { it.contains(marker) })
        assertEquals(Control.CONTINUE, repl.step("run").control)
    }

    @Test
    fun `step reads neither stdin nor secret input and keeps plain output clean`() {
        val h = harness("help")
        var calls = 0
        val repl = Repl(builtins, { _, io ->
            calls++
            io.err("plain failure")
            2
        }, h.io, Theme.PLAIN)
        repl.step("help")
        assertEquals(0, h.reads)
        assertEquals(0, h.secretReads)
        assertFalse(h.pending.isEmpty())
        assertEquals(1, calls)
        assertNoEsc(h.err)
    }

    @Test
    fun `run prints the banner then returns zero on clean EOF`() {
        val h = harness()
        val repl = Repl(builtins, { _, _ -> 0 }, h.io, Theme.PLAIN)
        assertEquals(0, repl.run())
        assertEquals(1, h.reads)
        assertEquals(2, h.out.size)
        assertTrue(h.out[0].contains("flit"))
        assertTrue(h.out[0].contains("help"))
        assertTrue(h.out[0].contains("exit"))
        assertTrue(h.out.none { it.endsWith("> ") }, "no prompt without a terminal")
        assertTrue(h.err.isEmpty())
        assertNoEsc(h.out + h.err)
    }

    @Test
    fun `run returns zero on EOF even after a dispatch failure`() {
        val h = harness()
        val repl = Repl(builtins, { _, _ -> 9 }, h.io, Theme.PLAIN)
        h.pending += "bogus"
        assertEquals(0, repl.run())
        assertEquals(9, repl.lastStatus)
    }

    @Test
    fun `run keeps the thrown-failure status across EOF without echoing it`() {
        val h = harness()
        var calls = 0
        val marker = "MARKER-NOT-ECHOED"
        val repl = Repl(builtins, { _, _ ->
            calls++
            throw IllegalStateException(marker)
        }, h.io, Theme.PLAIN)
        h.pending += "bogus"
        assertEquals(0, repl.run())
        assertEquals(1, repl.lastStatus)
        assertEquals(1, calls)
        assertEquals(listOf("command failed"), h.err)
        assertFalse(h.err.any { it.contains(marker) })
        assertFalse(h.out.any { it.contains(marker) })
        assertNoEsc(h.out + h.err)
    }

    @Test
    fun `run resets lastStatus to zero when exit follows a failed command`() {
        val h = harness("bogus", "exit")
        val seen = mutableListOf<List<String>>()
        val repl = Repl(builtins, { tokens, _ ->
            seen += tokens
            if (tokens[0] == "bogus") 9 else 0
        }, h.io, Theme.PLAIN)
        assertEquals(0, repl.run())
        assertEquals(0, repl.lastStatus)
        assertEquals(listOf(listOf("bogus")), seen)
    }

    @Test
    fun `run prints one prompt per read for interactive plain and stops at exit`() {
        val h = harness("help", "exit", "never-read")
        val seen = mutableListOf<List<String>>()
        val repl = Repl(builtins, { tokens, _ -> seen += tokens; 0 }, h.io, interactivePlain, "flit")
        assertEquals(0, repl.run())
        assertEquals(2, h.reads)
        assertEquals(2, h.raw.count { it == "flit> " })
        assertTrue(h.raw.all { '\n' !in it && '\r' !in it }, "prompt must stay on the current line")
        assertTrue(h.out.none { it == "flit> " }, "prompt must not use the newline-ending out sink")
        assertEquals(listOf(listOf("help")), seen)
        assertNoEsc(h.out + h.err)
        assertEquals(0, h.secretReads)
    }

    @Test
    fun `editor replaces readLine and is closed exactly once by the guarded runner`() {
        val lines = ArrayDeque(listOf("help", "exit"))
        var closes = 0
        var cleanup = 0
        val editor = object : InteractiveLineSource {
            override fun readLine(): String? = if (lines.isEmpty()) null else lines.removeFirst()
            override fun suspendEcho(block: () -> CharArray?): CharArray? = block()
            override fun close() { closes++ }
        }
        val h = harness()
        val io = h.io.copy(editor = editor)
        val seen = mutableListOf<List<String>>()
        val repl = Repl(builtins, { tokens, _ -> seen += tokens; 0 }, io, interactivePlain, "flit")
        val status = runReplGuarded({ repl.run() }, editor) { cleanup++ }
        assertEquals(0, status)
        assertEquals(listOf(listOf("help")), seen)
        assertEquals(0, h.reads, "the editor must replace the line reader")
        assertEquals(1, closes)
        assertEquals(1, cleanup)
        assertNoEsc(h.out + h.err)
    }

    @Test
    fun `guarded runner closes the editor even when the loop throws`() {
        var closes = 0
        var cleanup = 0
        val editor = object : InteractiveLineSource {
            override fun readLine(): String? = null
            override fun suspendEcho(block: () -> CharArray?): CharArray? = block()
            override fun close() { closes++ }
        }
        val failure = runCatching {
            runReplGuarded({ throw IllegalStateException("boom") }, editor) { cleanup++ }
        }
        assertTrue(failure.isFailure)
        assertEquals(1, closes)
        assertEquals(1, cleanup)
    }

    @Test
    fun `run stops on an exit alias without dispatching it`() {
        val h = harness("q")
        val seen = mutableListOf<List<String>>()
        val repl = Repl(builtins, { tokens, _ -> seen += tokens; 0 }, h.io, Theme.PLAIN)
        assertEquals(0, repl.run())
        assertTrue(seen.isEmpty())
        assertEquals(1, h.reads)
    }

    @Test
    fun `first run hint appears once across repeated runs`() {
        val h = harness("exit")
        val repl = Repl(builtins, { _, _ -> 0 }, h.io, Theme.PLAIN)
        assertEquals(0, repl.run())
        h.pending += "exit"
        assertEquals(0, repl.run())
        assertEquals(1, h.out.count { it.contains("Use help") })
        assertEquals(2, h.out.count { it.contains("help lists commands") })
    }
}
