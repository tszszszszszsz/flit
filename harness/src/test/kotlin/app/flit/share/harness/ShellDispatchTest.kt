package app.flit.share.harness

import app.flit.share.harness.shell.CommandRegistry
import app.flit.share.harness.shell.DiscoveryCollector
import app.flit.share.harness.shell.PeerCache
import app.flit.share.harness.shell.ReplIo
import app.flit.share.harness.shell.Session
import app.flit.share.harness.shell.SessionState
import app.flit.share.harness.shell.ShellCircleCommands
import app.flit.share.harness.shell.ShellCommands
import app.flit.share.harness.shell.ShellCourierCommands
import app.flit.share.harness.shell.ShellDiscoveryCommands
import app.flit.share.harness.shell.ShellGetFlow
import app.flit.share.harness.shell.ShellParcelCommands
import app.flit.share.harness.shell.ShellPanicCommands
import app.flit.share.harness.shell.ShellQrCommands
import app.flit.share.harness.shell.ShellRelayCommands
import app.flit.share.harness.shell.ShellSendFlow
import app.flit.share.harness.shell.ShellTrustCommands
import app.flit.share.harness.shell.Theme
import app.flit.share.protocol.Protocol
import app.flit.share.protocol.model.PeerInfo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * In-memory coverage for the installed shell's dispatch boundary. The defects
 * here were reachability failures: a registered group or verb produced a fixed
 * usage refusal or "command unavailable" instead of reaching its flow. Every
 * case uses a plain theme, a stopped collector and no child process, so the
 * assertions are PURE and no sink carries an ESC byte.
 */
class ShellDispatchTest {

    private class Sink {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val all: List<String> get() = out + err
        fun io() = ReplIo(readLine = { null }, out = { out += it }, err = { err += it })
    }

    private val registry = CommandRegistry(
        ShellCommands.builtins() + ShellDiscoveryCommands.commands() +
            ShellGetFlow.commands() + ShellSendFlow.commands() +
            ShellCircleCommands.commands() + ShellCourierCommands.commands() +
            ShellParcelCommands.commands() + ShellTrustCommands.commands() +
            ShellQrCommands.commands() + ShellRelayCommands.commands() +
            ShellPanicCommands.commands(),
    )

    private fun collector() = DiscoveryCollector(
        PeerCache(),
        Protocol.MULTICAST_PORT,
        {
            PeerInfo(
                alias = "Flit shell", version = Protocol.VERSION,
                fingerprint = "A".repeat(64), port = Protocol.DEFAULT_PORT, protocol = "https",
            )
        },
    )

    private fun dispatch(
        tokens: List<String>,
        sink: Sink,
        session: Session = Session(),
        history: ArrayDeque<String> = ArrayDeque(),
    ): Int = runBlocking { shellDispatch(tokens, sink.io(), registry, Theme.PLAIN, session, collector(), history) }

    @Test
    fun `relay status reaches the status verb`() {
        val sink = Sink()
        assertEquals(0, dispatch(listOf("relay", "status"), sink))
        assertFalse(sink.all.any { it.contains("usage:") }, sink.all.joinToString("\n"))
        assertTrue(sink.all.any { it.contains("relay") }, sink.all.joinToString("\n"))
    }

    @Test
    fun `panic banner reaches the banner verb and masks a version-shaped note`() {
        val sink = Sink()
        val status = dispatch(
            listOf("panic", "banner", "--fp", "AABBCCDD", "--note", "v2.7.1"), sink,
        )
        assertEquals(0, status)
        assertFalse(sink.all.any { it.contains("usage:") }, sink.all.joinToString("\n"))
        assertFalse(sink.joinedContains("v2.7.1"), sink.all.joinToString("\n"))
        assertTrue(sink.all.any { it.contains("panic alert") }, sink.all.joinToString("\n"))
    }

    @Test
    fun `uppercase group tokens reach the same verb`() {
        val sink = Sink()
        assertEquals(0, dispatch(listOf("PANIC", "BANNER", "--fp", "AABBCCDD"), sink))
        assertFalse(sink.all.any { it.contains("usage:") }, sink.all.joinToString("\n"))
    }

    @Test
    fun `panic forwarding still refuses without invoking the send seam`() {
        val sink = Sink()
        val status = dispatch(listOf("panic", "send", "10.0.0.1", "--forward"), sink)
        assertEquals(2, status)
        assertTrue(sink.all.any { it.contains("forwarding is not available") })
    }

    @Test
    fun `trust list reaches the roster verb`() {
        val sink = Sink()
        assertEquals(0, dispatch(listOf("trust", "list"), sink))
        assertFalse(sink.all.any { it.contains("command unavailable") }, sink.all.joinToString("\n"))
    }

    @Test
    fun `courier status reaches the courier verb`() {
        val sink = Sink()
        assertEquals(0, dispatch(listOf("courier", "status"), sink))
        assertFalse(sink.all.any { it.contains("usage:") }, sink.all.joinToString("\n"))
    }

    @Test
    fun `bare receive is routed to the consent gate`() {
        val sink = Sink()
        val status = dispatch(listOf("receive"), sink)
        assertFalse(status == 4, "receive must not fall through to the builtin refusal")
        assertFalse(sink.all.any { it.contains("command unavailable") }, sink.all.joinToString("\n"))
    }

    @Test
    fun `history records command names only`() {
        val sink = Sink()
        val history = ArrayDeque<String>()
        dispatch(listOf("help"), sink, history = history)
        dispatch(listOf("history"), sink, history = history)
        assertTrue(sink.all.any { it == "help" }, sink.all.joinToString("\n"))
        assertFalse(history.any { it.contains("://") })
    }

    @Test
    fun `forget clears learned secrets`() {
        val sink = Sink()
        val session = Session(SessionState(currentTarget = "flit://get?t=SECRETVALUE123"))
        assertTrue(session.secrets().isNotEmpty(), "the ticket value must be registered")
        assertEquals(0, dispatch(listOf("forget"), sink, session = session))
        assertTrue(session.secrets().isEmpty())
        assertFalse(sink.joinedContains("SECRETVALUE123"))
    }

    @Test
    fun `plain dispatch output has no escape byte`() {
        val sink = Sink()
        dispatch(listOf("relay", "status"), sink)
        dispatch(listOf("panic", "banner", "--fp", "AABBCCDD"), sink)
        dispatch(listOf("trust", "list"), sink)
        assertFalse(sink.all.any { line -> line.any { it == '\u001B' } })
    }

    private fun Sink.joinedContains(part: String): Boolean = all.any { it.contains(part) }
}
