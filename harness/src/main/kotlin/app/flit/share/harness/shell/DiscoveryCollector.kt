package app.flit.share.harness.shell

import app.flit.share.AnnounceAdmission
import app.flit.share.AnnounceInfo
import app.flit.share.protocol.discovery.UdpDiscovery
import app.flit.share.protocol.model.PeerInfo
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where a fingerprint became known. Discovery only ever supplies
 * [UNVERIFIED_ANNOUNCE]; a pin is created solely by QR, typed or stored input.
 */
enum class PinProvenance { UNVERIFIED_ANNOUNCE, QR, TYPED, STORED }

/** One roster row. The fingerprint is kept in memory in canonical form only. */
data class DiscoveredPeer(
    val fingerprint: String,
    val alias: String,
    val ip: String,
    val port: Int,
    val tls: Boolean,
    val deviceType: String?,
    val version: String,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val provenance: PinProvenance = PinProvenance.UNVERIFIED_ANNOUNCE,
)

/**
 * Bounded, clock-injected view of announced peers. Pure: no socket, no DNS,
 * no pin store, no platform clock other than the injected [now]. Every method
 * is synchronized so the UDP receive thread and the shell thread can share one
 * cache safely.
 */
class PeerCache(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    companion object {
        const val MAX_PEERS = 256
        const val TTL_MS = 60_000L
        private const val FINGERPRINT_CHARS = 64
        private const val MAX_INPUT_CHARS = 256
        private const val MIN_HEX_PREFIX = 4
        private const val MIN_ALIAS_PREFIX = 2
        private const val MAX_ALIAS_CHARS = 64
        private const val MAX_VERSION_CHARS = 64
        private const val MAX_DEVICE_TYPE_CHARS = 64
        private const val MAX_IP_CHARS = 64
        private const val MANUAL_PREFIX = "manual@"
    }

    /** Dummy identity used only to reuse core's on-link source rule below. */
    private val admissionFp = "A".repeat(FINGERPRINT_CHARS)
    private val admissionOwnFp = "B".repeat(FINGERPRINT_CHARS)

    private val peers = LinkedHashMap<String, DiscoveredPeer>()

    /**
     * Add or refresh one peer. Returns the stored row, or null when the input
     * is malformed, off-link, or the 256-entry cap blocks a new identity.
     * A refresh keeps the original first-seen time and never downgrades an
     * already trusted provenance to UNVERIFIED_ANNOUNCE.
     */
    @Synchronized
    fun upsert(fp: String, ip: String, info: PeerInfo): DiscoveredPeer? {
        val key = canonical(fp) ?: return null
        val host = ip.trim()
        if (host.isEmpty() || host.length > MAX_IP_CHARS || !onLinkNonLoopback(host)) return null
        if (info.port !in 1..65_535) return null
        val alias = info.alias.trim()
        if (alias.length > MAX_ALIAS_CHARS) return null
        val version = info.version.trim()
        if (version.isEmpty() || version.length > MAX_VERSION_CHARS) return null
        val deviceType = info.deviceType?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= MAX_DEVICE_TYPE_CHARS
        }
        val time = now()
        pruneLocked(time)
        val existing = peers[key]
        if (existing == null && peers.size >= MAX_PEERS) return null
        val row = DiscoveredPeer(
            fingerprint = key,
            alias = alias,
            ip = host,
            port = info.port,
            tls = info.protocol.equals("https", ignoreCase = true),
            deviceType = deviceType,
            version = version,
            firstSeenMs = existing?.firstSeenMs ?: time,
            lastSeenMs = time,
            // An announce can never create or upgrade a trust pin.
            provenance = existing?.provenance ?: PinProvenance.UNVERIFIED_ANNOUNCE,
        )
        peers[key] = row
        return row
    }

    /** Forget entries whose last-seen age reached TTL. Returns the count removed. */
    @Synchronized
    fun prune(): Int = pruneLocked(now())

    /** Fresh, stably ordered snapshot. Expired rows are hidden before return. */
    @Synchronized
    fun visible(): List<DiscoveredPeer> {
        pruneLocked(now())
        return peers.values.sortedWith(compareBy({ it.firstSeenMs }, { it.fingerprint }))
    }

    /**
     * Resolve an operator token to one row, an ambiguous set, nothing, or a
     * malformed-input verdict. Accepted forms are a full 64-hex fingerprint,
     * a hex prefix (4+ chars), or an alias (2+ chars, exact then prefix).
     * Hostile input is classified as Bad rather than echoed anywhere.
     */
    @Synchronized
    fun resolve(token: String): ResolveResult {
        val raw = token.trim()
        if (raw.isEmpty() || raw.length > FINGERPRINT_CHARS) return ResolveResult.Bad
        if (raw.any { it.isISOControl() || it.isWhitespace() }) return ResolveResult.Bad
        if (raw.startsWith(MANUAL_PREFIX, ignoreCase = true)) return ResolveResult.Bad
        val isHex = raw.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        val aliasLike = raw.first().isLetterOrDigit() &&
            raw.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
        if (!isHex && !aliasLike) return ResolveResult.Bad
        // One pruned snapshot for every branch: an expired row must be
        // invisible to an exact fingerprint lookup too, not just to prefixes.
        val fresh = visible()
        if (isHex && raw.length == FINGERPRINT_CHARS) {
            val key = canonical(raw) ?: return ResolveResult.Bad
            return fresh.firstOrNull { it.fingerprint == key }
                ?.let { ResolveResult.One(it) } ?: ResolveResult.None
        }
        if (isHex && raw.length >= MIN_HEX_PREFIX) {
            val prefix = raw.uppercase()
            return pick(fresh.filter { it.fingerprint.startsWith(prefix) })
        }
        if (raw.length < MIN_ALIAS_PREFIX) return ResolveResult.Bad
        var matches = fresh.filter { it.alias.equals(raw, ignoreCase = true) }
        if (matches.isEmpty()) {
            val lower = raw.lowercase()
            matches = fresh.filter { it.alias.lowercase().startsWith(lower) }
        }
        return pick(matches)
    }

    /** The canonical pin only when it came from a trusted source, never from an announce. */
    @Synchronized
    fun pinFor(fp: String): String? {
        val key = canonical(fp) ?: return null
        pruneLocked(now())
        val peer = peers[key] ?: return null
        if (peer.provenance == PinProvenance.UNVERIFIED_ANNOUNCE) return null
        return key
    }

    /** Attach a trusted provenance to a known peer. Announce provenance is refused. */
    @Synchronized
    fun markPin(fp: String, provenance: PinProvenance): Boolean {
        if (provenance == PinProvenance.UNVERIFIED_ANNOUNCE) return false
        val key = canonical(fp) ?: return false
        pruneLocked(now())
        val peer = peers[key] ?: return false
        peers[key] = peer.copy(provenance = provenance)
        return true
    }

    private fun pick(matches: List<DiscoveredPeer>): ResolveResult = when (matches.size) {
        0 -> ResolveResult.None
        1 -> ResolveResult.One(matches[0])
        else -> ResolveResult.Ambiguous(matches)
    }

    private fun pruneLocked(time: Long): Int {
        var removed = 0
        val it = peers.entries.iterator()
        while (it.hasNext()) {
            if (expired(it.next().value.lastSeenMs, time)) {
                it.remove()
                removed++
            }
        }
        return removed
    }

    /** Age >= TTL, with no overflow when the injected clock is extreme. */
    private fun expired(last: Long, time: Long): Boolean {
        if (time <= last) return false
        if (last < 0 && time > Long.MAX_VALUE + last) return true
        return time - last >= TTL_MS
    }

    /**
     * Reuse core's LAN rule instead of reimplementing it: a valid dummy
     * announce can only be refused by the on-link/non-loopback source check,
     * so the verdict is exactly that rule. No socket or DNS is involved.
     */
    private fun onLinkNonLoopback(ip: String): Boolean = AnnounceAdmission.admit(
        info = AnnounceInfo(
            fingerprint = admissionFp,
            alias = null,
            port = 1,
            protocol = null,
            sourceIp = ip,
        ),
        ownFp = admissionOwnFp,
        nowMs = 0L,
        seen = emptyMap(),
    )

    /** Trimmed, uppercased 64-hex form, or null for any unusable value. */
    private fun canonical(fp: String?): String? {
        if (fp == null || fp.length > MAX_INPUT_CHARS) return null
        val trimmed = fp.trim()
        if (trimmed.length != FINGERPRINT_CHARS) return null
        return buildString(FINGERPRINT_CHARS) {
            for (c in trimmed) {
                when (c) {
                    in '0'..'9' -> append(c)
                    in 'a'..'f' -> append(c - 32) // ASCII lower -> upper, locale-free
                    in 'A'..'F' -> append(c)
                    else -> return null
                }
            }
        }
    }
}

sealed interface ResolveResult {
    data class One(val peer: DiscoveredPeer) : ResolveResult
    data class Ambiguous(val matches: List<DiscoveredPeer>) : ResolveResult
    data object None : ResolveResult
    data object Bad : ResolveResult
}

/**
 * Listen-only wrapper around one [UdpDiscovery] daemon, owned by the shell
 * session. Honest egress wording: `announce = false` and a no-op
 * `registerPoster` mean no application announce and no identity published, but
 * `joinGroup` still emits IGMP membership traffic. This is "listen-only, no
 * announce, no register", never "zero egress".
 *
 * Lifecycle: the daemon is created at most once per session and torn down only
 * by [stop] (or [close], called from `exit`). A bounded `find` merely waits on
 * a deadline and reads the cache; it never calls [stop], so it cannot kill the
 * shared daemon for other commands. [UdpDiscovery.create] may throw on bind;
 * the exception is left to the caller, which degrades to an empty roster.
 */
class DiscoveryCollector(
    private val cache: PeerCache,
    private val udpPort: Int,
    private val own: () -> PeerInfo,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    private val lock = Any()
    private val stopped = AtomicBoolean(false)
    @Volatile private var discovery: UdpDiscovery? = null

    /**
     * Start the single daemon once. Suspend by contract because
     * [UdpDiscovery.start] suspends; that call is deliberately not wrapped in
     * `runCatching`. [UdpDiscovery.create] is allowed to throw on bind — it runs
     * before anything is published, so the caller can handle the failure and
     * this collector stays safely stoppable. A stopped collector never restarts.
     */
    suspend fun start() {
        synchronized(lock) {
            if (stopped.get() || discovery != null) return
        }
        val daemon = UdpDiscovery(
            udpPort = udpPort,
            own = own,
            onPeerDiscovered = { ip, info -> onAnnounce(ip, info) },
            registerPoster = { _, _, _, _ -> Unit }, // listen-only: never register back
            announce = false,
            nowMillis = now,
        )
        try {
            daemon.create() // may throw on bind; caller handles; nothing published yet
        } catch (failure: Throwable) {
            daemon.stop() // close any socket joined before the failure
            throw failure
        }
        var publish = false
        synchronized(lock) {
            if (!stopped.get() && discovery == null) {
                discovery = daemon
                publish = true
            }
        }
        if (!publish) {
            // stop() won the race between create() and publication: release the
            // sockets we just opened instead of leaking an unstoppable daemon.
            daemon.stop()
            return
        }
        if (stopped.get()) {
            // stop() landed after publication but before start: the daemon was
            // already torn down, so do not restart a closed socket here.
            return
        }
        daemon.start() // suspend call deliberately not wrapped in runCatching
    }

    /** One-shot teardown; safe before [start], from `exit`, and on repeated calls. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        val daemon = synchronized(lock) {
            val current = discovery
            discovery = null
            current
        }
        daemon?.stop()
    }

    fun peers(): List<DiscoveredPeer> = cache.visible()

    fun resolve(token: String): ResolveResult = cache.resolve(token)

    /**
     * Pure feed of one announce: no socket, no bind, no DNS resolution, no
     * register and no pin write. Textual host extraction is bounded, and no
     * failure path emits the fingerprint or address, so no error can leak a
     * secret or a platform clock value.
     */
    fun onAnnounce(ip: InetAddress, info: PeerInfo): DiscoveredPeer? {
        val host = runCatching { ip.hostAddress }.getOrNull() ?: return null
        return cache.upsert(info.fingerprint, host, info)
    }

    override fun close() = stop()
}
