package app.flit.share.harness.shell

import app.flit.share.protocol.model.PeerInfo
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure tests: no socket is opened and no DNS lookup is performed. */
class DiscoveryCollectorTest {

    private fun hex(n: Int, fill: Char = 'a'): String = fill.toString().repeat(n)
    private fun fp(seed: Char = 'a'): String = hex(64, seed)

    private fun info(
        fingerprint: String = fp(),
        alias: String = "alpha",
        port: Int = 8877,
        protocol: String = "https",
        version: String = "test1",
        deviceType: String? = "desktop",
    ): PeerInfo = PeerInfo(
        alias = alias,
        version = version,
        deviceModel = null,
        deviceType = deviceType,
        fingerprint = fingerprint,
        port = port,
        protocol = protocol,
        download = false,
    )

    /** Literal-only construction; never resolves a hostname. */
    private fun ipv4(a: Int, b: Int, c: Int, d: Int): InetAddress =
        InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

    private fun loopbackV6(): InetAddress =
        InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })

    private fun lanV6(): InetAddress =
        InetAddress.getByAddress(ByteArray(16).also { it[0] = 0xFD.toByte() })

    @Test
    fun `fingerprints are canonicalized to trimmed uppercase 64 hex and bad forms are refused`() {
        val cache = PeerCache({ 0L })
        val good = cache.upsert("  ${hex(64)}  ", "192.168.1.9", info(fingerprint = fp()))
        assertTrue(good != null)
        assertEquals(hex(64, 'A'), good.fingerprint)

        val mixed = cache.upsert(hex(32) + hex(32, 'A'), "10.0.0.7", info())
        assertTrue(mixed != null)
        assertEquals(hex(64, 'A'), mixed.fingerprint)
        assertEquals("10.0.0.7", mixed.ip)

        val second = cache.upsert(fp('b'), "172.16.0.1", info(fingerprint = fp('b')))
        assertTrue(second != null)
        assertEquals(hex(64, 'B'), second.fingerprint)
        assertEquals(2, cache.visible().size)

        for (bad in listOf(
            hex(63), hex(65), hex(64, 'z'), "", "   ",
            "manual@${hex(56)}", "aa:bb", hex(64).replace('a', 'g'),
        )) {
            assertNull(cache.upsert(bad, "192.168.1.9", info()), "accepted bad fingerprint: $bad")
        }
        assertEquals(2, cache.visible().size)
    }

    @Test
    fun `only on-link non-loopback sources are admitted`() {
        val cache = PeerCache({ 0L })
        val good = listOf("192.168.1.9", "10.0.0.7", "172.16.0.1", "169.254.42.7", "fd00::1", "fe80::1")
        good.forEachIndexed { i, ip ->
            val row = cache.upsert(hex(64, ('a'.code + i).toChar()), ip, info())
            assertTrue(row != null, "refused on-link address $ip")
            assertEquals(ip, row.ip)
        }

        for (bad in listOf("127.0.0.1", "8.8.8.8", "0.0.0.0", "224.0.0.1", "::1", "2001:db8::1", "not-an-ip", "")) {
            assertNull(cache.upsert(fp('f'), bad, info()), "accepted off-link address $bad")
        }
        assertEquals(good.size, cache.visible().size)

        val collector = DiscoveryCollector(PeerCache({ 0L }), 53317, { info(fingerprint = fp('9')) })
        assertNull(collector.onAnnounce(ipv4(127, 0, 0, 1), info()))
        assertNull(collector.onAnnounce(ipv4(8, 8, 8, 8), info()))
        assertNull(collector.onAnnounce(loopbackV6(), info()))
        assertTrue(collector.onAnnounce(ipv4(192, 168, 1, 9), info()) != null)
        assertTrue(collector.onAnnounce(lanV6(), info(fingerprint = fp('b'))) != null)
        assertEquals(2, collector.peers().size)
    }

    @Test
    fun `ttl expires at 60 seconds and a refresh keeps first seen but moves last seen`() {
        var clock = 0L
        val cache = PeerCache({ clock })
        val first = cache.upsert(fp(), "192.168.1.9", info(alias = "alpha"))!!
        assertEquals(0L, first.firstSeenMs)
        assertEquals(0L, first.lastSeenMs)

        clock = 59_999L
        val refreshed = cache.upsert(fp(), "192.168.1.9", info(alias = "beta"))!!
        assertEquals(0L, refreshed.firstSeenMs)
        assertEquals(59_999L, refreshed.lastSeenMs)
        assertEquals("beta", refreshed.alias)
        assertEquals(1, cache.visible().size)

        clock = 119_998L // exactly 59_999 after lastSeen: still visible
        assertEquals(1, cache.visible().size)
        assertEquals(0, cache.prune())

        clock = 119_999L // age == TTL_MS
        assertEquals(1, cache.prune())
        assertEquals(0, cache.visible().size)
    }

    @Test
    fun `cap of 256 refuses new peers but still refreshes known ones`() {
        val cache = PeerCache({ 0L })
        repeat(PeerCache.MAX_PEERS) { i ->
            val key = i.toString(16).padStart(64, '0')
            assertTrue(cache.upsert(key, "10.0.0.${i % 250 + 1}", info(fingerprint = key)) != null)
        }
        assertEquals(PeerCache.MAX_PEERS, cache.visible().size)

        val extra = hex(64, 'e')
        assertNull(cache.upsert(extra, "10.0.0.9", info(fingerprint = extra)))
        assertEquals(PeerCache.MAX_PEERS, cache.visible().size)

        val known = "0".repeat(64)
        assertTrue(cache.upsert(known, "10.0.0.9", info(fingerprint = known, alias = "refreshed")) != null)
        assertEquals(PeerCache.MAX_PEERS, cache.visible().size)
        assertEquals("refreshed", cache.resolve(known).let {
            (it as ResolveResult.One).peer.alias
        })
    }

    @Test
    fun `resolve returns one ambiguous none or bad without echoing tokens`() {
        val cache = PeerCache({ 0L })
        listOf(
            fp('a') to "alpha",
            (hex(63, 'a') + "b") to "zulu",
            fp('b') to "alpha",
            fp('c') to "charlie",
        ).forEach { (fingerprint, alias) ->
            assertTrue(cache.upsert(fingerprint, "192.168.1.9", info(fingerprint = fingerprint, alias = alias)) != null)
        }

        val exact = cache.resolve(hex(64, 'A')) as ResolveResult.One
        assertEquals(hex(64, 'A'), exact.peer.fingerprint)

        val short = cache.resolve("cccc") as ResolveResult.One
        assertEquals(hex(64, 'C'), short.peer.fingerprint)

        val aliasExact = cache.resolve("zulu") as ResolveResult.One
        assertEquals(hex(63, 'A') + "B", aliasExact.peer.fingerprint)

        val aliasPrefix = cache.resolve("char") as ResolveResult.One
        assertEquals(hex(64, 'C'), aliasPrefix.peer.fingerprint)

        val fpAmbiguous = cache.resolve(hex(63, 'a')) as ResolveResult.Ambiguous
        assertEquals(2, fpAmbiguous.matches.size)

        val aliasAmbiguous = cache.resolve("alpha") as ResolveResult.Ambiguous
        assertEquals(2, aliasAmbiguous.matches.size)

        assertTrue(cache.resolve(hex(64, 'd')) is ResolveResult.None)
        assertTrue(cache.resolve("nobody") is ResolveResult.None)

        for (bad in listOf(
            "", "  ", "flit://get?h=192.168.1.9&p=8877", "--yes", "manual@abc",
            "a b", "a=b", "a/b", "a\u0001b", hex(65), "x",
        )) {
            assertTrue(cache.resolve(bad) is ResolveResult.Bad, "classified hostile token as usable: $bad")
        }
    }

    @Test
    fun `announces never create pins and a trusted provenance survives a later announce`() {
        val cache = PeerCache({ 0L })
        val key = hex(64, 'A')
        val row = cache.upsert(fp(), "192.168.1.9", info())!!
        assertEquals(PinProvenance.UNVERIFIED_ANNOUNCE, row.provenance)
        assertNull(cache.pinFor(fp()))
        assertNull(cache.pinFor(hex(64, 'z')))

        assertFalse(cache.markPin(hex(64, 'd'), PinProvenance.QR))
        assertFalse(cache.markPin(fp(), PinProvenance.UNVERIFIED_ANNOUNCE))
        assertNull(cache.pinFor(fp()))

        assertTrue(cache.markPin(fp(), PinProvenance.QR))
        assertEquals(key, cache.pinFor(fp()))
        assertEquals(PinProvenance.QR, cache.resolve(key).let { (it as ResolveResult.One).peer.provenance })

        // A later announce refreshes the row but cannot downgrade its provenance.
        val refreshed = cache.upsert(fp(), "192.168.1.10", info(alias = "renamed"))!!
        assertEquals(PinProvenance.QR, refreshed.provenance)
        assertEquals(key, cache.pinFor(fp()))

        assertTrue(cache.markPin(fp(), PinProvenance.STORED))
        assertEquals(key, cache.pinFor(fp()))
        assertTrue(cache.markPin(fp(), PinProvenance.TYPED))
        assertEquals(PinProvenance.TYPED, cache.resolve(key).let { (it as ResolveResult.One).peer.provenance })
    }

    @Test
    fun `collector onAnnounce is a pure feed with no pin and stop is one shot`() {
        val cache = PeerCache({ 0L })
        val collector = DiscoveryCollector(cache, 53317, { info(fingerprint = fp('9')) })
        val row = collector.onAnnounce(ipv4(192, 168, 1, 9), info())!!
        assertEquals(hex(64, 'A'), row.fingerprint)
        assertEquals(1, collector.peers().size)
        assertNull(cache.pinFor(fp()))
        assertTrue(collector.resolve("aaaa") is ResolveResult.One)

        // No start() call: stop()/close() must be safe without any socket.
        collector.stop()
        collector.stop()
        collector.close()
        assertEquals(1, collector.peers().size)
    }

    @Test
    fun `start is suspend and collector is an AutoCloseable`() {
        val continuation = Class.forName("kotlin.coroutines.Continuation")
        val method = DiscoveryCollector::class.java.getDeclaredMethod("start", continuation)
        assertEquals("kotlin.coroutines.Continuation", method.parameterTypes.last().name)
        assertTrue(AutoCloseable::class.java.isAssignableFrom(DiscoveryCollector::class.java))
    }

    @Test
    fun `ttl boundary uses the declared 60s constant and both visible and prune honor it`() {
        assertEquals(60_000L, PeerCache.TTL_MS)

        var t = 5_000L
        val viaVisible = PeerCache({ t })
        viaVisible.upsert(fp(), "192.168.1.9", info())
        t = 5_000L + PeerCache.TTL_MS - 1
        assertEquals(1, viaVisible.visible().size, "one ms before TTL must stay visible")
        t = 5_000L + PeerCache.TTL_MS
        assertEquals(0, viaVisible.visible().size, "exact TTL must be hidden by visible()")
        assertTrue(viaVisible.resolve("aaaa") is ResolveResult.None)

        var p = 5_000L
        val viaPrune = PeerCache({ p })
        viaPrune.upsert(fp(), "192.168.1.9", info())
        p = 5_000L + PeerCache.TTL_MS - 1
        assertEquals(0, viaPrune.prune())
        p = 5_000L + PeerCache.TTL_MS
        assertEquals(1, viaPrune.prune(), "exact TTL must be reaped by prune()")
        assertEquals(0, viaPrune.visible().size)
    }

    @Test
    fun `canonical fingerprints collapse case and whitespace variants into one row`() {
        val cache = PeerCache({ 0L })
        val lower = hex(64, 'a')
        val upper = hex(64, 'A')
        val mixed = hex(32, 'a') + hex(32, 'A') // same 64-hex key, mixed case
        val first = cache.upsert("  $lower  ", "192.168.1.9", info(alias = "first"))!!
        val second = cache.upsert(upper, "10.0.0.7", info(alias = "second"))!!
        val third = cache.upsert(mixed, "172.16.0.1", info(alias = "third"))!!
        assertEquals(upper, first.fingerprint)
        assertEquals(upper, second.fingerprint)
        assertEquals(upper, third.fingerprint)
        assertEquals(1, cache.visible().size)
        assertEquals(0L, third.firstSeenMs)
        assertEquals("172.16.0.1", third.ip)
        assertEquals("third", cache.resolve(lower).let { (it as ResolveResult.One).peer.alias })
    }

    @Test
    fun `cap releases slots after ttl and admits a new identity again`() {
        assertEquals(256, PeerCache.MAX_PEERS)
        var clock = 0L
        val cache = PeerCache({ clock })
        repeat(PeerCache.MAX_PEERS) { i ->
            val key = i.toString(16).padStart(64, '0')
            assertTrue(cache.upsert(key, "10.0.0.${i % 250 + 1}", info(fingerprint = key)) != null)
        }
        val extra = hex(64, 'e')
        assertNull(cache.upsert(extra, "192.168.1.9", info(fingerprint = extra)))
        assertEquals(PeerCache.MAX_PEERS, cache.visible().size)

        clock = PeerCache.TTL_MS
        assertEquals(PeerCache.MAX_PEERS, cache.prune())
        assertTrue(cache.upsert(extra, "192.168.1.9", info(fingerprint = extra)) != null)
        assertEquals(1, cache.visible().size)
        assertEquals(hex(64, 'E'), cache.resolve(hex(4, 'e')).let { (it as ResolveResult.One).peer.fingerprint })
    }

    @Test
    fun `collector never derives a pin from an announced fingerprint`() {
        val cache = PeerCache({ 0L })
        val collector = DiscoveryCollector(cache, 53317, { info(fingerprint = fp('9')) })
        val row = collector.onAnnounce(ipv4(192, 168, 1, 9), info(fingerprint = fp('a')))!!
        assertEquals(PinProvenance.UNVERIFIED_ANNOUNCE, row.provenance)
        assertEquals(
            PinProvenance.UNVERIFIED_ANNOUNCE,
            (collector.resolve(hex(64, 'A')) as ResolveResult.One).peer.provenance,
        )
        assertTrue(collector.peers().all { it.provenance == PinProvenance.UNVERIFIED_ANNOUNCE })
        assertNull(cache.pinFor(hex(64, 'A')))

        // A pin appears only when a trusted provenance is marked explicitly.
        assertTrue(cache.markPin(hex(64, 'A'), PinProvenance.QR))
        assertEquals(hex(64, 'A'), cache.pinFor(hex(64, 'A')))
    }

    @Test
    fun `stop is one shot leaving no daemon and a stopped flag that stays set`() {
        val collector = DiscoveryCollector(PeerCache({ 0L }), 53317, { info(fingerprint = fp('9')) })
        val stoppedField = DiscoveryCollector::class.java.getDeclaredField("stopped").apply { isAccessible = true }
        val discoveryField = DiscoveryCollector::class.java.getDeclaredField("discovery").apply { isAccessible = true }
        val stopped = stoppedField.get(collector) as AtomicBoolean
        assertFalse(stopped.get())
        assertNull(discoveryField.get(collector))

        collector.stop()
        assertTrue(stopped.get())
        assertNull(discoveryField.get(collector))
        collector.stop()
        collector.close()
        assertTrue(stopped.get())
        assertNull(discoveryField.get(collector))
        assertEquals(0, collector.peers().size)
    }
}
