package app.flit.share.harness.shell

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pure tests for the shell's host and ticket commands; every effect is injected. */
class ShellDownloadFlowTest {

    private class Sinks(answers: List<String> = emptyList()) {
        private val queue = answers.toMutableList()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        fun io() = ReplIo(
            readLine = { if (queue.isEmpty()) null else queue.removeAt(0) },
            out = { out += it },
            err = { err += it },
        )
        fun joined(): String = (out + err).joinToString("\n")
    }

    private class Runtime {
        var starts = 0
        var lastArgv: List<String> = emptyList()
        var statusText = "host idle"
        var stops = 0
        var ticketCalls = 0
        var ticketArgv: List<String> = emptyList()

        val start: (List<String>) -> Int = { argv -> starts++; lastArgv = argv; 0 }
        val status: () -> String = { statusText }
        val stop: () -> Unit = { stops++ }
        val ticket: (List<String>) -> Int = { argv -> ticketCalls++; ticketArgv = argv; 0 }
    }

    private fun dispatch(
        tokens: List<String>,
        s: Sinks,
        r: Runtime,
        session: Session = Session(),
        theme: Theme = Theme.PLAIN,
    ) = runBlocking {
        ShellDownloadFlow.dispatch(tokens, s.io(), theme, session, r.start, r.status, r.stop, r.ticket)
    }

    private companion object {
        const val FP = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        const val TOKEN = "ABCDEFGH1234567890abcd"
        const val TICKET = "flit://get?h=192.168.1.12&p=53317&s=1&f=$FP&t=$TOKEN"
        const val ANCHOR = "FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210"
    }

    @Test
    fun commandsAreHostAndTicketWithTheDownloadGroup() {
        val specs = ShellDownloadFlow.commands()
        assertEquals(listOf("host", "ticket"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Download" && it.available })
        assertEquals(setOf("share"), specs.first { it.name == "host" }.aliases)
        assertTrue(specs.none { it.detail.contains(Regex("\\d+\\.\\d+")) })
        assertTrue(specs.none { it.detail.contains(TOKEN) })
    }

    @Test
    fun hostStartsWithConsentAndBuildsCanonicalArgv() {
        val s = Sinks()
        val r = Runtime()
        assertEquals(0, dispatch(
            listOf("host", "--dir", "/tmp/share", "--port", "53320", "--alias", "desk",
                "--token", TOKEN, "--hidden", "--yes"), s, r,
        ))
        assertEquals(1, r.starts)
        assertEquals(
            listOf("host", "--dir", "/tmp/share", "--port", "53320", "--alias", "desk",
                "--token", TOKEN, "--hidden"), r.lastArgv,
        )
        assertFalse(s.joined().contains(TOKEN))
    }

    @Test
    fun hostRefusesWithoutConsentAndCallsNoSeam() {
        val s = Sinks()
        val r = Runtime()
        assertEquals(2, dispatch(listOf("host", "--dir", "/tmp/share"), s, r))
        assertEquals(0, r.starts)
        assertTrue(s.joined().contains("confirmation required"))
    }

    @Test
    fun hostStatusAndStopAreReachable() {
        val s = Sinks()
        val r = Runtime()
        r.statusText = "host running"
        assertEquals(0, dispatch(listOf("host", "status"), s, r))
        assertTrue(s.joined().contains("host running"))
        assertEquals(0, dispatch(listOf("host", "stop"), s, r))
        assertEquals(1, r.stops)
    }

    @Test
    fun hostRefusesBadPortAndBadDirectory() {
        assertEquals(2, dispatch(listOf("host", "--port", "bad", "--yes"), Sinks(), Runtime()))
        assertEquals(2, dispatch(listOf("host", "--port", "70000", "--yes"), Sinks(), Runtime()))
        val dir = Sinks()
        assertEquals(2, dispatch(listOf("host", "--dir", "bad\u0001dir", "--yes"), dir, Runtime()))
        assertEquals(0, Runtime().starts)
    }

    @Test
    fun ticketListsThroughTheInjectedSeamWithoutEchoingTheToken() {
        val s = Sinks()
        val r = Runtime()
        assertEquals(0, dispatch(listOf("ticket", TICKET, "--yes"), s, r))
        assertEquals(1, r.ticketCalls)
        assertEquals(listOf("list", TICKET), r.ticketArgv)
        assertFalse(s.joined().contains(TOKEN))
        assertFalse(s.joined().contains(FP))
    }

    @Test
    fun ticketAllUsesGetAndAnExplicitAnchor() {
        val s = Sinks()
        val r = Runtime()
        assertEquals(0, dispatch(
            listOf("ticket", TICKET, "--all", "--host-fp", ANCHOR, "--yes"), s, r,
        ))
        assertEquals(
            listOf("get", TICKET, "--host-fp", ANCHOR, "--dest", "flit-downloads", "--all"),
            r.ticketArgv,
        )
        assertFalse(s.joined().contains(ANCHOR))
        assertFalse(s.joined().contains(TOKEN))
    }

    @Test
    fun ticketRefusesMalformedCodesAndMissingConsent() {
        val bad = Sinks()
        assertEquals(2, dispatch(listOf("ticket", "not-a-ticket", "--yes"), bad, Runtime()))
        assertTrue(bad.joined().contains("invalid download ticket"))

        val noConsent = Sinks()
        val r = Runtime()
        assertEquals(2, dispatch(listOf("ticket", TICKET), noConsent, r))
        assertEquals(0, r.ticketCalls)
        assertTrue(noConsent.joined().contains("confirmation required"))
    }

    @Test
    fun plainOutputForHostAndTicketCarriesNoEscapeOrFullFingerprint() {
        val outputs = ArrayList<String>()
        val r = Runtime()
        val hostStatus = Sinks()
        dispatch(listOf("host", "status"), hostStatus, r)
        outputs += hostStatus.joined()
        val s = Sinks()
        dispatch(listOf("ticket", TICKET, "--yes"), s, r)
        outputs += s.joined()
        assertTrue(outputs.isNotEmpty())
        assertTrue(outputs.none { it.contains('\u001B') })
        assertTrue(outputs.none { it.contains(FP) })
        assertTrue(outputs.none { it.contains(TOKEN) })
    }
}
