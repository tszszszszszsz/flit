package app.flit.share.harness.shell

import app.flit.share.protocol.model.PeerInfo
import java.net.InetAddress
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PURE composition of the three W2 discovery seams in their real call order:
 *
 * ```
 * PeerCache.upsert / DiscoveryCollector.onAnnounce  ->  collector state
 *                   -> ShellDiscoveryCommands.dispatch(peers|find|use|info)
 * ```
 *
 * Nothing here opens a socket, joins a multicast group, resolves a hostname,
 * reads the platform clock, starts the collector daemon or dials a peer. The
 * clock is injected into [PeerCache] and [DiscoveryCollector]; announce sources
 * are literal IPv4 bytes built with [InetAddress.getByAddress], never names;
 * `collector.start()` is deliberately never called and the injected `probe`
 * replaces every network read in `info`. All output is captured in memory and
 * rendered under [Theme.PLAIN].
 *
 * The assertions pin the security boundaries of the whole chain: an announced
 * fingerprint is UNVERIFIED and can never become a pin or a `--host-fp`
 * default, no field carrying a token/URI/version/full pin/ESC reaches a sink,
 * and every refused selector returns 2 with one of the fixed bodies without
 * echoing the caller's token.
 */
class DiscoveryIntegrationTest {

    private class Fixture {
        var now: Long = 1_000L
        val own: PeerInfo = peerInfo(fp("EE"), alias = "self", port = 1)
        val cache = PeerCache(now = { now })
        val collector = DiscoveryCollector(cache, udpPort = 0, own = { own }, now = { now })

        /** Direct cache write: the first stage of the composition. */
        fun seed(prefix: String, alias: String, ip: String, port: Int = 8443): String {
            val key = fp(prefix)
            cache.upsert(key, ip, peerInfo(key, alias, port))
            return key
        }

        /**
         * Pure announce feed through the collector: literal IPv4 only, no DNS,
         * no socket, no registerPoster and no pin write. Returns the stored row
         * so the test can assert that the announce was actually admitted.
         */
        fun announce(
            prefix: String,
            alias: String,
            host: Int = 20,
            port: Int = 8443,
            payload: PeerInfo? = null,
        ): DiscoveredPeer? {
            val key = fp(prefix)
            return collector.onAnnounce(ipv4(192, 168, 1, host), payload ?: peerInfo(key, alias, port))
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
    fun peersCompositionRendersUpsertedAndAnnouncedRowsWithShortFingerprintsOnly() = runBlocking {
        val f = Fixture()
        val seeded = f.seed("A1", "alpha", "192.168.1.20")
        val announced = f.announce("B2", "bravo", host = 21)!!
        assertEquals(PinProvenance.UNVERIFIED_ANNOUNCE, announced.provenance)

        val s = Sinks()
        val session = Session()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("peers"), s.io(), Theme.PLAIN, session, f.collector,
        )
        assertEquals(0, status)
        assertEquals(2, f.collector.peers().size)
        assertTrue(s.joined().contains(seeded.take(12)))
        assertTrue(s.joined().contains(announced.fingerprint.take(12)))
        assertClean(s.joined(), seeded, announced.fingerprint)
        assertNoPin(session, f.cache, seeded, announced.fingerprint)
    }

    @Test
    fun findCompositionReportsTheInjectedWaitAndRendersTheSameCacheWithoutStartingADaemon() = runBlocking {
        val f = Fixture()
        val seeded = f.seed("C3", "charlie", "192.168.1.22")
        val announced = f.announce("D4", "delta", host = 23)!!
        assertTrue(daemonIsNull(f.collector))

        val s = Sinks()
        val before = f.collector.peers().map { it.fingerprint }
        val status = ShellDiscoveryCommands.dispatch(
            listOf("find", "--wait=0"), s.io(), Theme.PLAIN, Session(), f.collector,
        )
        assertEquals(0, status)
        assertTrue(s.all().any { it.contains("0 ms") }, "find must report the real wait, not a fixed deadline")
        assertTrue(s.all().any { it.contains("listen-only, no announce, no register") })
        assertFalse(s.joined().contains("8 s"))
        assertTrue(s.joined().contains(seeded.take(12)))
        assertTrue(s.joined().contains(announced.fingerprint.take(12)))
        assertEquals(before, f.collector.peers().map { it.fingerprint })
        // A bounded find waits and reads; it never starts or stops the shared daemon.
        assertTrue(daemonIsNull(f.collector))
        assertClean(s.joined(), seeded, announced.fingerprint)
    }

    @Test
    fun useCompositionSetsOnlyTheTargetAndNeverPinsAnAnnouncedFingerprint() = runBlocking {
        val f = Fixture()
        val announced = f.announce("15", "echo", host = 24, port = 9443)!!
        val key = announced.fingerprint
        val session = Session()

        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("use", key.take(12)), s.io(), Theme.PLAIN, session, f.collector,
        )
        assertEquals(0, status)
        assertEquals("192.168.1.24:9443", session.state.currentTarget)
        assertNoPin(session, f.cache, key)
        assertFalse(s.joined().contains(key))
        assertClean(s.joined(), key)
        // With no pin there is no trust anchor to inject into a later command.
        assertEquals(listOf("list"), session.applyDefaults(listOf("list")))
        assertEquals(listOf("get", "1"), session.applyDefaults(listOf("get", "1")))
    }

    @Test
    fun infoCompositionUsesInjectedProbeButKeepsUnverifiedProvenanceAndHidesHostileFields() = runBlocking {
        val f = Fixture()
        val announced = f.announce("26", "foxtrot", host = 25)!!
        val key = announced.fingerprint
        val session = Session()
        var calls = 0
        val hostilePin = "B".repeat(64)
        val probe: (DiscoveredPeer) -> PeerInfo? = { peer ->
            calls++
            peerInfo(
                fingerprint = hostilePin,
                alias = "$SECRET?t=$SECRET",
                port = peer.port,
                version = VERSION_CANARY,
                deviceType = "$SECRET?t=$SECRET",
            )
        }

        val s = Sinks()
        val status = ShellDiscoveryCommands.dispatch(
            listOf("info", key.take(12)), s.io(), Theme.PLAIN, session, f.collector, probe,
        )
        assertEquals(0, status)
        assertEquals(1, calls)
        assertTrue(s.joined().contains(key.take(12)))
        // Provenance and fingerprint come from the cache, never from the probe.
        assertFalse(s.joined().contains(hostilePin))
        assertEquals(PinProvenance.UNVERIFIED_ANNOUNCE, f.collector.peers().single().provenance)
        assertNoPin(session, f.cache, key)
        assertClean(s.joined(), key, hostilePin)
        // `info` is read-only with respect to session state.
        assertNull(session.state.currentTarget)
    }

    @Test
    fun fixedRefusalsReturnTwoWithExactBodiesAndNeverEchoTheSelector() = runBlocking {
        val f = Fixture()
        val shared = "CAFE1234ABCD"
        f.seed("${shared}0", "one", "192.168.1.30")
        f.seed("${shared}1", "two", "192.168.1.31")
        val announced = f.announce("37", "unique", host = 32)!!
        val session = Session()
        var probeCalls = 0
        val probe: (DiscoveredPeer) -> PeerInfo? = { probeCalls++; null }
        val secretSelector = "flit://get?t=$SECRET"

        // Unknown command, missing selector, bad selectors and no-match all use
        // one fixed line on the error sink, in that exact wording under PLAIN.
        val fixed = listOf(
            listOf("BOGUS", SECRET) to "unknown discovery command",
            listOf("use") to "invalid selector",
            // Alias-shaped but unknown -> no-match; structural shapes -> bad.
            listOf("use", SECRET) to "no matching nearby device",
            listOf("use", secretSelector) to "invalid selector",
            listOf("use", "a\u001B") to "invalid selector",
            listOf("use", "manual@$SECRET") to "invalid selector",
            listOf("use", "FFFF") to "no matching nearby device",
            listOf("info", SECRET) to "no matching nearby device",
            listOf("info", secretSelector) to "invalid selector",
            listOf("find", "--wait", SECRET) to "invalid wait",
        )
        fixed.forEach { (tokens, body) ->
            val s = Sinks()
            val status = ShellDiscoveryCommands.dispatch(tokens, s.io(), Theme.PLAIN, session, f.collector, probe)
            assertEquals(2, status, "tokens: $tokens")
            assertEquals(listOf(body), s.err, "tokens: $tokens")
            assertTrue(s.out.isEmpty(), "tokens: $tokens")
            assertFalse(s.joined().contains(SECRET), "tokens: $tokens")
            assertFalse(s.joined().contains("flit://"), "tokens: $tokens")
            assertFalse(s.joined().contains(announced.fingerprint), "tokens: $tokens")
            assertClean(s.joined(), announced.fingerprint)
        }

        // Ambiguous uses a fixed multi-line body on the out sink and no error.
        val amb = Sinks()
        val ambStatus = ShellDiscoveryCommands.dispatch(
            listOf("use", shared), amb.io(), Theme.PLAIN, session, f.collector, probe,
        )
        assertEquals(2, ambStatus)
        assertEquals("Multiple peers match that selector.", amb.out.first())
        assertEquals("Refine the selector and try again:", amb.out[1])
        assertTrue(amb.err.isEmpty())
        assertEquals(4, amb.out.size) // header, refinement hint, two short rows
        assertTrue(amb.out[2].contains(fp("${shared}0").take(12)))
        assertTrue(amb.out[3].contains(fp("${shared}1").take(12)))
        assertClean(amb.joined())

        // No refusal reached the injected probe or mutated the session.
        assertEquals(0, probeCalls)
        assertNoPin(session, f.cache, announced.fingerprint)
        assertNull(session.state.currentTarget)
    }

    @Test
    fun scanAndSelectAliasesTakeTheSameCompositionPaths() = runBlocking {
        val f = Fixture()
        val announced = f.announce("48", "golf", host = 26)!!
        val session = Session()

        val scan = Sinks()
        assertEquals(0, ShellDiscoveryCommands.dispatch(
            listOf("scan", "--wait=0"), scan.io(), Theme.PLAIN, session, f.collector,
        ))
        assertTrue(scan.all().any { it.contains("0 ms") })

        val select = Sinks()
        assertEquals(0, ShellDiscoveryCommands.dispatch(
            listOf("select", announced.fingerprint.take(12)), select.io(), Theme.PLAIN, session, f.collector,
        ))
        assertEquals("192.168.1.26:8443", session.state.currentTarget)
        assertNoPin(session, f.cache, announced.fingerprint)
        assertClean(scan.joined() + select.joined(), announced.fingerprint)
    }

    @Test
    fun everyCommandUnderPlainEmitsNoSecretVersionFullPinOrEscape() = runBlocking {
        val f = Fixture()
        // Hostile announced fields: a token URI in alias/deviceType, a version
        // claim, an ESC byte, and a 64-hex pin smuggled into a field.
        val pinned = f.seed("59", "$SECRET?t=$SECRET", "192.168.1.27")
        val hostile = peerInfo(
            fingerprint = fp("6A"),
            alias = "$SECRET?t=$SECRET\u001B",
            version = VERSION_CANARY,
            deviceType = "C".repeat(64),
        )
        val announced = f.announce("6A", "ignored", host = 28, payload = hostile)!!
        val session = Session()
        val allOutput = ArrayList<String>()

        suspend fun collect(tokens: List<String>) {
            val s = Sinks()
            val status = ShellDiscoveryCommands.dispatch(tokens, s.io(), Theme.PLAIN, session, f.collector) { null }
            assertEquals(0, status, "tokens: $tokens")
            allOutput.addAll(s.all())
        }

        collect(listOf("peers"))
        collect(listOf("find", "--wait=0"))
        collect(listOf("use", announced.fingerprint.take(12)))
        collect(listOf("info", announced.fingerprint.take(12)))

        val text = allOutput.joinToString("\n")
        assertTrue(text.isNotBlank())
        assertClean(text, pinned, announced.fingerprint, "C".repeat(64))
        assertFalse(text.contains(SECRET))
        assertFalse(text.contains(VERSION_CANARY))
        assertFalse(text.contains("C".repeat(12) + "C".repeat(12)))
        assertNoPin(session, f.cache, pinned, announced.fingerprint)
        assertEquals("192.168.1.28:8443", session.state.currentTarget)
        assertEquals(listOf("list"), session.applyDefaults(listOf("list")))
    }

    private companion object {
        const val SECRET = "TOPSECRET-CANARY-1234"
        const val VERSION_CANARY = "v9.9.9-VERSION-CANARY"

        /** Canonical 64-hex uppercase key with a distinct, resolvable prefix. */
        fun fp(prefix: String): String = (prefix + "F".repeat(64)).take(64).uppercase(Locale.ROOT)

        /** Literal IPv4 bytes only: no hostname is ever resolved. */
        fun ipv4(a: Int, b: Int, c: Int, d: Int): InetAddress =
            InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

        fun peerInfo(
            fingerprint: String,
            alias: String,
            port: Int = 8443,
            version: String = VERSION_CANARY,
            deviceType: String? = "desktop",
        ): PeerInfo = PeerInfo(
            alias = alias,
            version = version,
            deviceModel = null,
            deviceType = deviceType,
            fingerprint = fingerprint,
            port = port,
            protocol = "https",
            download = false,
        )
    }

    /** No ESC, secret, version claim, flit URI or full 64-hex pin may escape. */
    private fun assertClean(text: String, vararg fullFps: String) {
        assertFalse(text.contains('\u001B'), "ESC byte reached a sink")
        assertFalse(text.contains(SECRET), "secret reached a sink")
        assertFalse(text.contains(VERSION_CANARY), "version reached a sink")
        assertFalse(text.contains("flit://"), "URI reached a sink")
        assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text), "full pin reached a sink")
        fullFps.forEach { assertFalse(text.contains(it), "full fingerprint reached a sink: $it") }
    }

    private fun assertNoPin(session: Session, cache: PeerCache, vararg fps: String) {
        assertNull(session.state.currentPeerFp)
        fps.forEach { assertNull(cache.pinFor(it), "discovery created a pin for $it") }
        assertTrue(cache.visible().all { it.provenance == PinProvenance.UNVERIFIED_ANNOUNCE })
    }

    /**
     * Read-only evidence that no daemon exists: discovery commands must only
     * read the cache. Mirrors the seam used by DiscoveryCollectorTest.
     */
    private fun daemonIsNull(collector: DiscoveryCollector): Boolean {
        val field = DiscoveryCollector::class.java.getDeclaredField("discovery")
        field.isAccessible = true
        return field.get(collector) == null
    }
}
