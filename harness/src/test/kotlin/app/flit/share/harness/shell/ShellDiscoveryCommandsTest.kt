package app.flit.share.harness.shell

import app.flit.share.protocol.model.PeerInfo
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure tests for the discovery command surface. The collector is a real
 * [DiscoveryCollector] over a seeded [PeerCache] whose clock is injected; it is
 * never started, so no socket, multicast group or registration is touched. The
 * probe is an injected lambda. Everything runs on the plain theme, so no ESC
 * byte can appear and no full 64-hex fingerprint may be rendered.
 */
class ShellDiscoveryCommandsTest {

    private class Fixture {
        var now: Long = 1_000L
        val own: PeerInfo = info(fingerprint("99", "11"), "self", 1)
        val cache = PeerCache(now = { now })
        val collector = DiscoveryCollector(cache, udpPort = 0, own = { own }, now = { now })

        fun seed(n: Int, alias: String, ip: String, port: Int = 8443): String {
            val fp = fingerprint("$n", "11")
            cache.upsert(fp, ip, info(fp, alias, port))
            return fp
        }

        fun seedShared(prefix: String, n: Int, alias: String, ip: String): String {
            val fp = fingerprint(prefix, "%02X".format(n))
            cache.upsert(fp, ip, info(fp, alias, 8443))
            return fp
        }
    }

    private class Sinks {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        fun io(): ReplIo = ReplIo(readLine = { null }, out = { out.add(it) }, err = { err.add(it) })
        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")
    }

    @Test
    fun commandsAreExactlyFourDiscoverySpecsWithTheSettledAliases() {
        val specs = ShellDiscoveryCommands.commands()
        assertEquals(listOf("peers", "find", "use", "info"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Discovery" })
        assertTrue(specs.all { it.available })
        assertEquals(emptySet<String>(), specs.first { it.name == "peers" }.aliases)
        assertEquals(setOf("scan"), specs.first { it.name == "find" }.aliases)
        assertEquals(setOf("select"), specs.first { it.name == "use" }.aliases)
        assertEquals(emptySet<String>(), specs.first { it.name == "info" }.aliases)
    }

    @Test
    fun helpLinesCarryNoVersionSloganControlByteOrFullPin() {
        ShellDiscoveryCommands.commands().forEach { spec ->
            assertTrue(spec.helpLine.isNotBlank() && spec.detail.isNotBlank())
            val text = spec.helpLine + spec.detail
            assertFalse(text.any { it.isISOControl() })
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text))
            assertFalse(text.contains("flit://"))
            assertFalse(text.contains(Regex("[0-9A-Fa-f]{64}")))
        }
    }

    @Test
    fun peersRendersTheVisibleCacheWithShortFingerprintsOnly() = runBlocking {
        val f = Fixture()
        val fp = f.seed(1, "alpha", "192.168.1.20")
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("peers"), s.io(), Theme.PLAIN, Session(), f.collector,
        )
        assertEquals(0, status)
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun peersOnAnEmptyCachePrintsABoundedLine() = runBlocking {
        val f = Fixture()
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("peers"), s.io(), Theme.PLAIN, Session(), f.collector,
        )
        assertEquals(0, status)
        assertTrue(s.all().isNotEmpty())
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun findReportsTheRequestedWaitAndRendersTheSameCacheWithoutStartingADaemon() = runBlocking {
        val f = Fixture()
        val fp = f.seed(2, "bravo", "192.168.1.21")
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("find", "--wait", "1"), s.io(), Theme.PLAIN, Session(), f.collector,
        )
        assertEquals(0, status)
        // findBegin prints the actual wait in milliseconds, never a hardcoded 8 s.
        assertTrue(s.all().any { it.contains("1000") })
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
        // No start() was called: the fixture never opened a socket or joined a group.
    }

    @Test
    fun findAcceptsTheScanAliasAndAnExplicitZeroWait() = runBlocking {
        val f = Fixture()
        f.seed(3, "charlie", "192.168.1.22")
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("scan", "--wait=0"), s.io(), Theme.PLAIN, Session(), f.collector,
        )
        assertEquals(0, status)
        assertTrue(s.all().any { it.contains('0') })
    }

    @Test
    fun findRefusesInvalidWaitsWithFixedBodiesAndNoEcho() = runBlocking {
        val f = Fixture()
        for (bad in listOf("CANARY-WAIT", "-4", "--wait")) {
            val s = Sinks()
            val status = ShellDiscoveryCommands.dispatch(
                listOf("find", "--wait", bad), s.io(), Theme.PLAIN, Session(), f.collector,
            )
            assertEquals(2, status)
            assertFalse(s.joined().contains("CANARY"))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
    }

    @Test
    fun useSetsOnlyTheTargetAfterAnUnambiguousResolve() = runBlocking {
        val f = Fixture()
        val fp = f.seed(4, "delta", "192.168.1.23", port = 9443)
        val session = Session()
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("use", fp.take(12)), s.io(), Theme.PLAIN, session, f.collector,
        )
        assertEquals(0, status)
        assertEquals("192.168.1.23:9443", session.state.currentTarget)
        // An announced fingerprint is UNVERIFIED: no pin may be created.
        assertNull(session.state.currentPeerFp)
        assertFalse(s.joined().contains(fp))
    }

    @Test
    fun useHonoursTheSelectAlias() = runBlocking {
        val f = Fixture()
        val fp = f.seed(5, "echo", "192.168.1.24")
        val session = Session()
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("select", fp.take(12)), s.io(), Theme.PLAIN, session, f.collector,
        )
        assertEquals(0, status)
        assertEquals("192.168.1.24:8443", session.state.currentTarget)
        assertNull(session.state.currentPeerFp)
    }

    @Test
    fun ambiguousSelectorReturnsTwoAndLeavesTheSessionUntouched() = runBlocking {
        val f = Fixture()
        val shared = "0123456789AB"
        f.seedShared(shared, 1, "first", "192.168.1.30")
        f.seedShared(shared, 2, "second", "192.168.1.31")
        val session = Session()
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("use", shared), s.io(), Theme.PLAIN, session, f.collector,
        )
        assertEquals(2, status)
        assertNull(session.state.currentTarget)
        assertNull(session.state.currentPeerFp)
        assertTrue(s.all().isNotEmpty())
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun unknownBadAndMissingSelectorsReturnFixedRefusalsWithoutEcho() = runBlocking {
        val f = Fixture()
        f.seed(6, "foxtrot", "192.168.1.25")
        val session = Session()
        val canary = "CANARY-DO-NOT-ECHO"
        for (selector in listOf(canary, "flit://t=CANARY", "", "a\u001B")) {
            val s = Sinks()
            val status = ShellDiscoveryCommands.dispatch(
                listOf("use", selector), s.io(), Theme.PLAIN, session, f.collector,
            )
            assertEquals(2, status)
            assertFalse(s.joined().contains("CANARY"))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
        assertNull(session.state.currentTarget)
    }

    @Test
    fun infoRendersDetailFromTheInjectedProbeWithoutDialing() = runBlocking {
        val f = Fixture()
        val fp = f.seed(7, "golf", "192.168.1.26")
        var calls = 0
        val probe: (DiscoveredPeer) -> PeerInfo? = { peer ->
            calls++
            info(fp, "refreshed", peer.port)
        }
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("info", fp.take(12)), s.io(), Theme.PLAIN, Session(), f.collector, probe,
        )
        assertEquals(0, status)
        assertEquals(1, calls)
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun infoWithTheDefaultProbeRendersCachedDetailAndTouchesNoNetwork() = runBlocking {
        val f = Fixture()
        val fp = f.seed(8, "hotel", "192.168.1.27")
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("info", fp.take(12)), s.io(), Theme.PLAIN, Session(), f.collector,
        )
        assertEquals(0, status)
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
    }

    @Test
    fun infoAmbiguousReturnsTwoWithoutEchoingTheSelector() = runBlocking {
        val f = Fixture()
        val shared = "ABCDEF012345"
        f.seedShared(shared, 3, "one", "192.168.1.40")
        f.seedShared(shared, 4, "two", "192.168.1.41")
        val s = Sinks()
        var calls = 0
        val probe: (DiscoveredPeer) -> PeerInfo? = { calls++; null }
        val status = ShellDiscoveryCommands.dispatch(
            listOf("info", shared), s.io(), Theme.PLAIN, Session(), f.collector, probe,
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.all().isNotEmpty())
    }

    @Test
    fun unknownCommandReturnsTwoWithAFixedBodyAndNoEcho() = runBlocking {
        val f = Fixture()
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("CANARY-COMMAND", "x", "y"), s.io(), Theme.PLAIN, Session(), f.collector,
        )
        assertEquals(2, status)
        assertFalse(s.joined().contains("CANARY"))
        assertTrue(s.all().isNotEmpty())
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun infoUnknownAndBadSelectorsReturnFixedRefusalsWithoutEchoOrProbe() = runBlocking {
        val f = Fixture()
        f.seed(10, "juliett", "192.168.1.29")
        var calls = 0
        val probe: (DiscoveredPeer) -> PeerInfo? = { calls++; null }
        val canary = "CANARY-DO-NOT-ECHO"
        // None, Bad, Bad (URI), Bad (control byte), Bad (manual@) in that order.
        for (selector in listOf(canary, "flit://t=CANARY", "", "a\u001B", "manual@$canary")) {
            val s = Sinks()
            val status = ShellDiscoveryCommands.dispatch(
                listOf("info", selector), s.io(), Theme.PLAIN, Session(), f.collector, probe,
            )
            assertEquals(2, status)
            assertFalse(s.joined().contains("CANARY"))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
        // A refused selector never reaches the injected probe.
        assertEquals(0, calls)
    }

    @Test
    fun ambiguousUseDoesNotOverwriteAnExistingTargetOrPin() = runBlocking {
        val f = Fixture()
        val chosen = f.seed(11, "kilo", "192.168.1.32", port = 9443)
        val session = Session()
        val setup = Sinks()
        assertEquals(0, ShellDiscoveryCommands.dispatch(
            listOf("use", chosen.take(12)), setup.io(), Theme.PLAIN, session, f.collector,
        ))
        assertEquals("192.168.1.32:9443", session.state.currentTarget)

        // Two distinct peers share the alias prefix "lim"; the uppercase token
        // cannot be echoed because every rendered alias/hex is lowercase-or-hex.
        f.seed(12, "lima", "192.168.1.33")
        f.seed(13, "limb", "192.168.1.34")
        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("use", "LIM"), s.io(), Theme.PLAIN, session, f.collector,
        )
        assertEquals(2, status)
        assertEquals("192.168.1.32:9443", session.state.currentTarget)
        assertNull(session.state.currentPeerFp)
        assertTrue(s.joined().contains("Multiple peers match that selector."))
        assertFalse(s.joined().contains("LIM"))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun findCapsLargeWaitsAtThirtySecondsAndReportsTheExactValue() = runBlocking {
        val f = Fixture()
        f.seed(14, "november", "192.168.1.35")
        val s = Sinks()
        // findBegin is emitted before the bounded delay; cancel the long deadline
        // so the test asserts the reported cap without actually waiting 30 s.
        withTimeoutOrNull(500L) {
            ShellDiscoveryCommands.dispatch(
                listOf("find", "--wait", "60"), s.io(), Theme.PLAIN, Session(), f.collector,
            )
        }
        assertTrue(s.all().any { it.contains("30000 ms") })
        assertFalse(s.joined().contains("60000"))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun findDefaultWaitIsEightSecondsAndReportedExactly() = runBlocking {
        val f = Fixture()
        val s = Sinks()
        withTimeoutOrNull(500L) {
            ShellDiscoveryCommands.dispatch(
                listOf("find"), s.io(), Theme.PLAIN, Session(), f.collector,
            )
        }
        assertTrue(s.all().any { it.contains("8000 ms") })
        assertFalse(s.joined().contains("8 s"))
    }

    @Test
    fun infoProbeRunsOnlyForAnUnambiguousResolve() = runBlocking {
        val f = Fixture()
        val unique = f.seed(15, "oscar", "192.168.1.35")
        val shared = "FEDCBA012345"
        f.seedShared(shared, 7, "papa", "192.168.1.36")
        f.seedShared(shared, 8, "quebec", "192.168.1.37")
        var calls = 0
        val probe: (DiscoveredPeer) -> PeerInfo? = { calls++; null }
        val session = Session()
        session.observe(SessionState(currentTarget = "10.0.0.1:1234"))

        // One: exactly one probe call.
        val one = Sinks()
        assertEquals(0, ShellDiscoveryCommands.dispatch(
            listOf("info", unique.take(12)), one.io(), Theme.PLAIN, session, f.collector, probe,
        ))
        assertEquals(1, calls)

        // None: hex prefix that matches no cached peer.
        val none = Sinks()
        assertEquals(2, ShellDiscoveryCommands.dispatch(
            listOf("info", "9999"), none.io(), Theme.PLAIN, session, f.collector, probe,
        ))
        assertEquals(1, calls)

        // Ambiguous: two peers share this hex prefix.
        val ambiguous = Sinks()
        assertEquals(2, ShellDiscoveryCommands.dispatch(
            listOf("info", shared), ambiguous.io(), Theme.PLAIN, session, f.collector, probe,
        ))
        assertEquals(1, calls)

        // Bad: empty token.
        val bad = Sinks()
        assertEquals(2, ShellDiscoveryCommands.dispatch(
            listOf("info", ""), bad.io(), Theme.PLAIN, session, f.collector, probe,
        ))
        assertEquals(1, calls)

        // Unknown command: no probe at all.
        val unknown = Sinks()
        assertEquals(2, ShellDiscoveryCommands.dispatch(
            listOf("bogus", unique.take(12)), unknown.io(), Theme.PLAIN, session, f.collector, probe,
        ))
        assertEquals(1, calls)

        // No `info` path touched the session, including the ambiguous one.
        assertEquals("10.0.0.1:1234", session.state.currentTarget)
        assertNull(session.state.currentPeerFp)
    }

    @Test
    fun discoveryCommandsNeverCreateATrustPin() = runBlocking {
        val f = Fixture()
        val fp = f.seed(16, "romeo", "192.168.1.38", port = 9443)
        val session = Session()
        // A probe that reports a different full fingerprint still cannot turn
        // the announced identity into a pin.
        val probe: (DiscoveredPeer) -> PeerInfo? = { info("B".repeat(64), "refreshed", 9443) }

        val infoSinks = Sinks()
        assertEquals(0, ShellDiscoveryCommands.dispatch(
            listOf("info", fp.take(12)), infoSinks.io(), Theme.PLAIN, session, f.collector, probe,
        ))
        assertNull(session.state.currentPeerFp)
        assertFalse(infoSinks.joined().contains("B".repeat(64)))

        val useSinks = Sinks()
        assertEquals(0, ShellDiscoveryCommands.dispatch(
            listOf("use", fp.take(12)), useSinks.io(), Theme.PLAIN, session, f.collector, probe,
        ))
        assertEquals("192.168.1.38:9443", session.state.currentTarget)
        assertNull(session.state.currentPeerFp)
        assertFalse(useSinks.joined().contains("B".repeat(64)))

        // With no pin, no --host-fp default can be injected into a later command.
        assertEquals(listOf("list"), session.applyDefaults(listOf("list")))
    }

    @Test
    fun noDiscoveryOutputEmitsEscapeOrVersionClaimUnderPlain() = runBlocking {
        val f = Fixture()
        val fp = f.seed(17, "sierra", "192.168.1.39")
        val versionLike = "v2.9.4-beta"
        f.cache.upsert(fp, "192.168.1.39", info(fp, "sierra", 8443).copy(version = versionLike))

        val allOutput = ArrayList<String>()
        suspend fun collect(tokens: List<String>) {
            val s = Sinks()
            ShellDiscoveryCommands.dispatch(tokens, s.io(), Theme.PLAIN, Session(), f.collector)
            allOutput.addAll(s.all())
        }

        collect(listOf("peers"))
        collect(listOf("find", "--wait=0"))
        collect(listOf("use", fp.take(12)))
        collect(listOf("info", fp.take(12)))
        collect(listOf("BOGUS"))
        collect(listOf("use", "flit://t=CANARY"))

        assertTrue(allOutput.isNotEmpty())
        assertTrue(allOutput.none { it.contains('\u001B') })
        assertFalse(allOutput.any { it.contains(versionLike) })
        assertFalse(allOutput.any { it.contains("CANARY") })
        assertFalse(allOutput.any { it.contains("flit://") })
        assertFalse(allOutput.any { it.contains(fp) })
    }

    private companion object {
        fun info(fp: String, alias: String, port: Int): PeerInfo = PeerInfo(
            alias = alias,
            version = "test",
            deviceType = "desktop",
            fingerprint = fp,
            port = port,
            protocol = "https",
        )

        /** 64 uppercase hex characters: [head] followed by repeated [tail]. */
        fun fingerprint(head: String, tail: String): String =
            (head + tail.repeat(40)).take(64).uppercase(Locale.ROOT)
    }
}
