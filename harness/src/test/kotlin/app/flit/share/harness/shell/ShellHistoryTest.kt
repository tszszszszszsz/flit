package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * PURE tests for the bounded shell history seam: no socket, clock, environment
 * or terminal. All command names and lines are synthetic; no secret or full
 * command line is recorded anywhere in this suite.
 */
class ShellHistoryTest {

    @Test
    fun `blank comment and over-long lines have no name`() {
        assertNull(ShellHistory.nameOf(""))
        assertNull(ShellHistory.nameOf("   "))
        assertNull(ShellHistory.nameOf("\t \t"))
        assertNull(ShellHistory.nameOf("# comment here"))
        assertNull(ShellHistory.nameOf("   # indented comment"))
        assertNull(ShellHistory.nameOf("x".repeat(ShellLine.MAX_LINE_LENGTH + 1)))
    }

    @Test
    fun `first token is folded with Locale ROOT`() {
        assertEquals("get", ShellHistory.nameOf("GET a.txt"))
        assertEquals("help", ShellHistory.nameOf("  HeLp  "))
        // Locale-sensitive fold is pinned to ROOT, not the default locale.
        assertEquals("i\u0307", ShellHistory.nameOf("\u0130 argument"))
    }

    @Test
    fun `arguments are dropped and no full line is recorded`() {
        assertEquals("get", ShellHistory.nameOf("get --pin 123456 /tmp/report.bin"))
        assertEquals(
            listOf("get"),
            ShellHistory.append(emptyList(), ShellHistory.nameOf("get --pin 123456 /tmp/report.bin")!!),
        )
    }

    @Test
    fun `append keeps newest last without mutating input`() {
        val entries = mutableListOf("get", "help")
        assertEquals(listOf("get", "help", "status"), ShellHistory.append(entries, "status"))
        assertEquals(listOf("get", "help"), entries)
        assertEquals(listOf("status"), ShellHistory.append(emptyList(), "status"))
    }

    @Test
    fun `append caps at fifty dropping the oldest entry`() {
        val full = (1..ShellHistory.CAPACITY).map { "n$it" }
        val withNext = ShellHistory.append(full, "next")
        assertEquals(ShellHistory.CAPACITY, withNext.size)
        assertEquals(listOf("n2") + (3..ShellHistory.CAPACITY).map { "n$it" } + "next", withNext)
        assertEquals("next", withNext.last())

        val withAnother = ShellHistory.append(withNext, "last")
        assertEquals(ShellHistory.CAPACITY, withAnother.size)
        assertEquals("last", withAnother.last())
        assertEquals("n3", withAnother.first())
    }
}
