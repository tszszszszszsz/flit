package app.flit.share.harness.shell

import app.flit.share.DownloadToken
import app.flit.share.protocol.relay.RelayCore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure tests for the relay command surface. No socket is opened, no token is
 * printed, and the injected [Sinks.call] is only ever a counting fake: this
 * slice must never start a daemon, dial a peer or claim a send route.
 */
class ShellRelayCommandsTest {

    private class Sinks {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var calls = 0
        var reads = 0
        var hiddenReads = 0

        fun io(): ReplIo = ReplIo(
            readLine = { reads++; null },
            out = { out.add(it) },
            err = { err.add(it) },
            readSecret = { _: String -> hiddenReads++; null },
        )

        fun call(): (List<String>) -> Int = { calls++; 0 }

        fun all(): List<String> = out + err

        fun joined(): String = all().joinToString("\n")
    }

    private companion object {
        const val STRONG_TOKEN = "Kx7!pQ2#vL9zRt4"
        const val WEAK_TOKEN = "canary"
        const val HEAD = "relay"
    }

    @Test
    fun commandsAreExactlyOneRelaySpecWithNoAlias() {
        val specs = ShellRelayCommands.commands()
        assertEquals(listOf("relay"), specs.map { it.name })
        assertEquals("Operator", specs.single().group)
        assertEquals(emptySet<String>(), specs.single().aliases)
        assertTrue(specs.single().available)
    }

    @Test
    fun helpLineAndDetailCarryNoVersionSecretFullPinUriOrControlByte() {
        ShellRelayCommands.commands().forEach { spec ->
            val text = spec.helpLine + spec.detail
            assertTrue(spec.helpLine.isNotBlank() && spec.detail.isNotBlank())
            assertFalse(text.any { it.isISOControl() })
            assertFalse(Regex("""v\d+\.\d+""").containsMatchIn(text))
            assertFalse(text.contains("flit://"))
            assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text))
        }
    }

    @Test
    fun tokenReportMapsTheExistingRelayCoreRulesWithoutEchoingTheToken() {
        val missing = ShellRelayCommands.tokenReport(null)
        assertFalse(missing.strong)
        assertEquals("missing-token", missing.problem)
        missing.problem?.let { assertFalse(missing.note.contains(it)) }

        val short = ShellRelayCommands.tokenReport("12345678901")
        assertFalse(short.strong)
        assertEquals("weak-token", short.problem)

        val fewChars = ShellRelayCommands.tokenReport("aaaaaaaaaaaaaaaa")
        assertFalse(fewChars.strong)
        assertEquals("weak-token", fewChars.problem)

        val strong = ShellRelayCommands.tokenReport(STRONG_TOKEN)
        assertTrue(strong.strong)
        assertNull(strong.problem)
        assertFalse(strong.note.contains(STRONG_TOKEN))
        assertFalse(strong.note.contains("proof"))

        val minted = DownloadToken.mint()
        val report = ShellRelayCommands.tokenReport(minted)
        assertTrue(report.strong)
        assertTrue(RelayCore.isStrongToken(minted))
        assertFalse(report.note.contains(minted))
    }

    @Test
    fun setupOnLoopbackPrintsBoundedGuidanceWithoutStartingOrCallingAnything() {
        val s = Sinks()
        val status = ShellRelayCommands.dispatch(
            listOf("relay", "setup"), s.io(), Theme.PLAIN, s.call(),
        )
        assertEquals(0, status)
        assertTrue(s.out.isNotEmpty())
        assertTrue(s.err.isEmpty())
        assertEquals(0, s.calls)
        assertEquals(0, s.reads)
        assertEquals(0, s.hiddenReads)
        assertTrue(s.joined().contains("no listener starts"))
        assertTrue(s.joined().contains("does not dial relays"))
        assertTrue(s.joined().contains("opt-in and last"))
        assertTrue(s.joined().contains("example bind: 127.0.0.1:53318"))
        assertTrue(s.out.size <= 8)
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun setupAcceptsExplicitLoopbackFormsWithoutAToken() {
        for (host in listOf("localhost", "::1", "[::1]", "127.42.1.9")) {
            val s = Sinks()
            val status = ShellRelayCommands.dispatch(
                listOf("relay", "setup", "--host", host), s.io(), Theme.PLAIN, s.call(),
            )
            assertEquals(0, status, host)
            assertTrue(s.joined().contains("example bind: $host:53318"), host)
            assertTrue(s.all().none { it.contains('\u001B') })
        }
    }

    @Test
    fun setupAcceptsANonLoopbackBindOnlyWithAStrongTokenAndNeverEchoesIt() {
        val s = Sinks()
        val status = ShellRelayCommands.dispatch(
            listOf("relay", "setup", "--host", "0.0.0.0", "--port", "54444",
                "--token", STRONG_TOKEN),
            s.io(), Theme.PLAIN, s.call(),
        )
        assertEquals(0, status)
        assertTrue(s.joined().contains("example bind: 0.0.0.0:54444"))
        assertFalse(s.joined().contains(STRONG_TOKEN))
        assertEquals(0, s.calls)
        assertTrue(s.all().none { it.contains('\u001B') })

        val minted = Sinks()
        assertEquals(0, ShellRelayCommands.dispatch(
            listOf("relay", "setup", "--host=192.168.1.9", "--token=" + DownloadToken.mint()),
            minted.io(), Theme.PLAIN, minted.call(),
        ))
        assertEquals(0, minted.calls)
    }

    @Test
    fun setupRefusesNonLoopbackWithoutAStrongTokenBeforeAnyInstructionOrCall() {
        val cases = listOf(
            listOf("relay", "setup", "--host", "0.0.0.0"),
            listOf("relay", "setup", "--host", "192.168.1.9", "--token", WEAK_TOKEN),
            listOf("relay", "setup", "--host=0.0.0.0", "--token=12345678901"),
            listOf("relay", "setup", "--host", "0.0.0.0", "--token", ""),
            // A hostname that merely starts with "127." is not loopback.
            listOf("relay", "setup", "--host", "127.evil.example"),
        )
        cases.forEach { tokens ->
            val s = Sinks()
            val status = ShellRelayCommands.dispatch(tokens, s.io(), Theme.PLAIN, s.call())
            assertEquals(2, status, tokens.toString())
            assertEquals(1, s.err.size, tokens.toString())
            assertTrue(s.out.isEmpty(), tokens.toString())
            assertEquals(0, s.calls)
            assertFalse(s.joined().contains(WEAK_TOKEN))
            assertFalse(s.joined().contains("12345678901"))
            assertFalse(s.joined().contains("flit://"))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
        assertTrue(ShellRelayCommands.dispatch(
            cases[0], Sinks().io(), Theme.PLAIN, { 0 },
        ) == 2)
    }

    @Test
    fun setupRefusesInvalidHostPortAndOptionsWithFixedBodiesAndNoEcho() {
        val canary = "CANARY-DO-NOT-ECHO"
        val cases = listOf(
            listOf("relay", "setup", "--host", "bad host"),
            listOf("relay", "setup", "--host", "a\u001B"),
            listOf("relay", "setup", "--host"),
            listOf("relay", "setup", "--host=" + "x".repeat(300)),
            listOf("relay", "setup", "--port", "70000"),
            listOf("relay", "setup", "--port=abc"),
            listOf("relay", "setup", "--token"),
            listOf("relay", "setup", "--" + canary),
        )
        cases.forEach { tokens ->
            val s = Sinks()
            val status = ShellRelayCommands.dispatch(tokens, s.io(), Theme.PLAIN, s.call())
            assertEquals(2, status, tokens.toString())
            assertEquals("invalid relay option", s.err.single(), tokens.toString())
            assertEquals(0, s.calls)
            assertFalse(s.joined().contains(canary))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
    }

    @Test
    fun statusPrintsBoundedOptInAndNoRouteClaimWithoutStartingOrCallingAnything() {
        val s = Sinks()
        val status = ShellRelayCommands.dispatch(
            listOf("relay", "status"), s.io(), Theme.PLAIN, s.call(),
        )
        assertEquals(0, status)
        assertEquals(0, s.calls)
        assertEquals(0, s.reads)
        assertEquals(0, s.hiddenReads)
        assertTrue(s.err.isEmpty())
        assertTrue(s.joined().contains("opt-in and last"))
        assertTrue(s.joined().contains("no relay route"))
        assertTrue(s.joined().contains("no relay token is held"))
        assertFalse(s.joined().contains("reachable"))
        assertFalse(s.joined().contains("route enabled"))
        assertTrue(s.out.size <= 6)
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun unknownHeadAndSubReturnFixedRefusalsWithoutEcho() {
        val canary = "CANARY-COMMAND"
        val cases = listOf(
            emptyList<String>(),
            listOf(canary, "setup"),
            listOf("relay"),
            listOf("relay", canary),
            listOf("relay", "up"),
            listOf("relay", "route", canary, "on"),
        )
        cases.forEach { tokens ->
            val s = Sinks()
            val status = ShellRelayCommands.dispatch(tokens, s.io(), Theme.PLAIN, s.call())
            assertEquals(2, status, tokens.toString())
            assertEquals("usage: relay setup | status", s.err.single(), tokens.toString())
            assertEquals(0, s.calls)
            assertFalse(s.joined().contains(canary))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
    }

    @Test
    fun subverbsAreCaseInsensitiveAndDoNotReadInput() {
        val s = Sinks()
        assertEquals(0, ShellRelayCommands.dispatch(
            listOf("RELAY", "SETUP", "--port", "54444"), s.io(), Theme.PLAIN, s.call(),
        ))
        assertEquals(0, s.reads)
        assertEquals(0, s.hiddenReads)
        assertEquals(0, s.calls)
        assertTrue(s.joined().contains("example bind: 127.0.0.1:54444"))
    }

    @Test
    fun noRelayOutputEmitsEscapeSecretVersionOrFullPinUnderPlain() {
        val all = ArrayList<String>()
        val token = DownloadToken.mint()
        val inputs = listOf(
            listOf("relay", "setup"),
            listOf("relay", "setup", "--host", "0.0.0.0", "--token", token),
            listOf("relay", "setup", "--host=0.0.0.0", "--token", "canary-token"),
            listOf("relay", "setup", "--port", "70000"),
            listOf("relay", "status"),
            listOf("relay", "bogus"),
            listOf("bogus", "setup"),
        )
        inputs.forEach { tokens ->
            val s = Sinks()
            ShellRelayCommands.dispatch(tokens, s.io(), Theme.PLAIN, s.call())
            all.addAll(s.all())
        }
        assertTrue(all.isNotEmpty())
        assertTrue(all.none { it.contains('\u001B') })
        assertFalse(all.any { it.contains(token) })
        assertFalse(all.any { it.contains("canary-token") })
        assertFalse(all.any { Regex("""v\d+\.\d+""").containsMatchIn(it) })
        assertFalse(all.any { Regex("[0-9A-Fa-f]{64}").containsMatchIn(it) })
        assertFalse(all.any { it.contains("0.3.1") })
    }
}
