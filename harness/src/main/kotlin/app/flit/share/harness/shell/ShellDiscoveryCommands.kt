package app.flit.share.harness.shell

import app.flit.share.protocol.model.PeerInfo
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * The four discovery commands exposed by the interactive shell.
 *
 * Everything here is a pure presentation/routing layer over an already-running
 * listener: [find] waits one bounded deadline, it never starts a daemon; [use]
 * and [info] only read the cache. Discovery never writes a trust pin and never
 * starts a transfer, host, relay or registration action. The injected [probe]
 * is the only way [info] can learn live details; its default is a no-op, so
 * dispatching with default arguments performs no network I/O at all.
 */
object ShellDiscoveryCommands {

    private const val GROUP = "Discovery"
    private const val DEFAULT_WAIT_SECONDS = 8L
    private const val MAX_WAIT_SECONDS = 30L
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65_535

    // Fixed refusals: none of these carries a caller token, a fingerprint, a
    // URI, a version or a slogan. A rejected selector is dropped, never echoed.
    private const val NO_MATCH = "no matching nearby device"
    private const val BAD_SELECTOR = "invalid selector"
    private const val BAD_WAIT = "invalid wait"
    private const val UNKNOWN_COMMAND = "unknown discovery command"

    /** The exact discovery surface, in registration order. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "peers",
            group = GROUP,
            helpLine = "show nearby devices",
            detail = "Render the current listen-only discovery cache. Read-only: never changes the target or trust state.",
        ),
        CommandSpec(
            name = "find",
            group = GROUP,
            helpLine = "wait briefly for nearby devices",
            detail = "Wait one bounded deadline for the running listener, then render the same cache. With --wait S, wait S seconds, capped and reported exactly.",
            aliases = setOf("scan"),
        ),
        CommandSpec(
            name = "use",
            group = GROUP,
            helpLine = "select a nearby device as target",
            detail = "Resolve a unique selector and set only the current target. A discovered announcement never becomes a trust pin.",
            aliases = setOf("select"),
        ),
        CommandSpec(
            name = "info",
            group = GROUP,
            helpLine = "show details for a nearby device",
            detail = "Resolve a selector and render its details. Live details come only from an injected probe; without one this reads the cache and dials nothing.",
        ),
    )

    /**
     * Route one already-tokenised command. Returns 0 on success and 2 on any
     * refusal (unknown command, missing/invalid selector, invalid wait, no match,
     * ambiguity). The selector token is never included in any output line.
     */
    suspend fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        collector: DiscoveryCollector,
        probe: (DiscoveredPeer) -> PeerInfo? = { null },
    ): Int {
        val command = tokens.firstOrNull()?.let(::canonical)
            ?: return refuse(io, theme, UNKNOWN_COMMAND)
        return when (command) {
            "peers" -> {
                val peers = collector.peers()
                if (peers.isEmpty()) PeerViews.empty(io.out)
                else PeerViews.roster(peers, theme, io.out)
                0
            }
            "find" -> find(tokens, io, theme, collector)
            "use" -> use(tokens, io, theme, session, collector)
            "info" -> info(tokens, io, theme, collector, probe)
            else -> refuse(io, theme, UNKNOWN_COMMAND)
        }
    }

    private suspend fun find(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        collector: DiscoveryCollector,
    ): Int {
        val waitMs = waitMs(tokens) ?: return refuse(io, theme, BAD_WAIT)
        PeerViews.findBegin(waitMs, theme, io.out)
        // One bounded deadline on the already-running listener. No start(),
        // no stop(), no registerPoster, no announce, no exitProcess. If the wait
        // is cancelled the exception propagates while the session daemon stays
        // alive; stopping it belongs only to the shell exit path.
        delay(waitMs)
        // findResult renders this same cache (roster or bounded empty lines).
        PeerViews.findResult(collector.peers(), theme, io.out)
        return 0
    }

    private fun use(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        collector: DiscoveryCollector,
    ): Int {
        val selector = tokens.getOrNull(1) ?: return refuse(io, theme, BAD_SELECTOR)
        return when (val resolved = collector.resolve(selector)) {
            is ResolveResult.One -> {
                val peer = resolved.peer
                // Observe only the target; an announced fingerprint is UNVERIFIED
                // and is never copied into currentPeerFp (no pin from discovery).
                session.observe(
                    SessionState(currentTarget = "${peer.ip}:${peer.port}", currentPeerFp = null),
                )
                io.out(theme.render(Tone.SUCCESS, "target updated"))
                0
            }
            is ResolveResult.Ambiguous -> {
                PeerViews.ambiguous(resolved.matches, io.out)
                2
            }
            ResolveResult.None -> refuse(io, theme, NO_MATCH)
            ResolveResult.Bad -> refuse(io, theme, BAD_SELECTOR)
        }
    }

    private fun info(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        collector: DiscoveryCollector,
        probe: (DiscoveredPeer) -> PeerInfo?,
    ): Int {
        val selector = tokens.getOrNull(1) ?: return refuse(io, theme, BAD_SELECTOR)
        return when (val resolved = collector.resolve(selector)) {
            is ResolveResult.One -> {
                val cached = resolved.peer
                // A probe may refresh presentation fields only. The fingerprint
                // and its UNVERIFIED provenance are never replaced by an announce,
                // a failed probe falls back to the cached row, and control bytes
                // or an out-of-range port from an injected probe reach no view.
                val shown = probeOrNull(probe, cached)?.let { fresh ->
                    cached.copy(
                        alias = fresh.alias.filter { !it.isISOControl() },
                        port = fresh.port.takeIf { it in MIN_PORT..MAX_PORT } ?: cached.port,
                        tls = fresh.protocol.equals("https", ignoreCase = true),
                        deviceType = fresh.deviceType?.filter { !it.isISOControl() },
                        version = fresh.version.filter { !it.isISOControl() },
                    )
                } ?: cached
                PeerViews.detail(shown, fullFp = false, theme = theme, out = io.out)
                0
            }
            is ResolveResult.Ambiguous -> {
                PeerViews.ambiguous(resolved.matches, io.out)
                2
            }
            ResolveResult.None -> refuse(io, theme, NO_MATCH)
            ResolveResult.Bad -> refuse(io, theme, BAD_SELECTOR)
        }
    }

    /**
     * Parse `--wait S` (seconds), or null for an invalid value. Every `--wait`
     * occurrence is checked: a malformed trailing flag must not be silently
     * masked by an earlier valid one. Absence is the default, not a refusal.
     */
    private fun waitMs(tokens: List<String>): Long? {
        var chosen: Long? = null
        var i = 1
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token == "--wait" -> {
                    val parsed = secondsToMs(tokens.getOrNull(i + 1) ?: return null)
                        ?: return null
                    if (chosen == null) chosen = parsed
                    i++ // consume the value; it is not a flag token
                }
                token.startsWith("--wait=") -> {
                    val parsed = secondsToMs(token.substring("--wait=".length)) ?: return null
                    if (chosen == null) chosen = parsed
                }
            }
            i++
        }
        return chosen ?: (DEFAULT_WAIT_SECONDS * 1000L)
    }

    private fun secondsToMs(raw: String): Long? {
        val seconds = raw.toLongOrNull() ?: return null
        if (seconds < 0) return null
        return minOf(seconds, MAX_WAIT_SECONDS) * 1000L
    }

    private fun canonical(token: String): String =
        when (val lower = token.lowercase(Locale.ROOT)) {
            "scan" -> "find"
            "select" -> "use"
            else -> lower
        }

    /** A failing probe degrades to the cached row; it never fails the command. */
    private fun probeOrNull(
        probe: (DiscoveredPeer) -> PeerInfo?,
        peer: DiscoveredPeer,
    ): PeerInfo? = try {
        probe(peer)
    } catch (failure: Exception) {
        null
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.render(Tone.WARN, body))
        return 2
    }
}
