package app.flit.share.harness.shell

import app.flit.share.protocol.model.PanicAlert
import app.flit.share.protocol.panic.PanicCore
import java.util.Locale

/** Presentation style of one informational banner line. */
enum class PanicBannerStyle { HEADER, BODY, RELAY, SAFETY }

/** One bounded, already-sanitized line of an inbound panic banner. */
data class PanicBannerLine(val style: PanicBannerStyle, val text: String)

/**
 * The panic surface of the interactive shell: `panic send` and `panic banner`.
 *
 * Both verbs are informational. `send` hands a canonical one-shot argv to an
 * injected [call] only after a fresh consent decision; HTTP 200 is reported as
 * "accepted (200)", never as delivered. `banner` renders an inbound alert as
 * text only: it forwards nothing, acknowledges nothing, dials no relay and
 * changes no trust state. Attribution names an origin only when that origin is
 * in the caller-supplied QR-known set; an announced fingerprint alone is never
 * promoted to a known identity.
 *
 * Fail-closed boundaries:
 * - No command here calls `exitProcess`, opens a socket, starts a job or
 *   reimplements `PanicCore` / `ProtocolClient`.
 * - No refusal echoes a selector, note, fingerprint, token or version.
 * - Every dynamic string passes through [Theme.renderSafe]; a plain theme emits
 *   no ESC byte and no full 64-hex pin.
 * - There is deliberately no `forward` verb and no relay flag.
 */
object ShellPanicCommands {

    private const val GROUP = "Operator"
    private const val MIN_FP_CHARS = 4
    private const val DEFAULT_NOTE = "check in when you can"
    private const val MAX_TARGET_CHARS = 256

    private const val SAFETY =
        "informational only; nothing changes on this device; the shell never forwards or acts on an alert"

    // Fixed refusals. None carries an argument, note, pin, token, version, tag
    // or terminal escape byte; a rejected input is dropped, never echoed.
    private const val UNKNOWN_SUB = "usage: panic send | banner"
    private const val NO_TARGET = "no panic target"
    private const val BAD_TARGET = "invalid panic target"
    private const val BAD_OPTION = "invalid panic option"
    private const val ANCHOR_BOUNDARY = "TLS anchor is not available for panic send"
    private const val NO_ALERT = "no alert identity"
    private const val BAD_ALERT = "invalid alert identity"
    private const val BAD_HOPS = "invalid hop count"
    private const val FORWARD_REFUSED = "forwarding is not available"
    private const val NOT_ACCEPTED = "alert not accepted (status not reported)"

    private val PIN = Regex("[0-9A-Fa-f]{64}")
    private val SPACE = Regex("\\s+")
    private val SGR_REMNANT = Regex("""\[[0-9;?]*[A-Za-z]""")
    private val VERSION_CLAIM = Regex(
        """\b(?:version|ver|v)[-_\s]*\d+(?:\.\d+){1,3}\b|(?<![\d.])\d+\.\d+\.\d+(?!\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val VALUE_FLAGS = setOf("--text", "--host-fp", "--fp", "--origin", "--note", "--hops", "--known")
    private val BOOL_FLAGS = setOf("--yes", "--forward")

    /** The exact panic surface, in registration order. No aliases. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "panic",
            group = GROUP,
            helpLine = "submit a check-in or show an inbound alert",
            detail =
                "panic send <target> [--text NOTE] submits a signed informational check-in after explicit confirmation; " +
                    "HTTP 200 is accepted, not proof a human saw the alert. " +
                    "panic banner [--fp FP] [--origin FP] [--note NOTE] [--hops N] [--known FP] " +
                    "renders an inbound alert without forwarding or acting on it. " +
                    "An origin is named only when it is QR-known; an announced fingerprint is never promoted to a trust anchor.",
        ),
    )

    /**
     * Route one already-tokenised `panic` line. Returns 0 on success, 2 on any
     * refusal (unknown verb, bad option, missing consent, forward attempt) and
     * 3 when the injected send seam did not accept the check-in. [call] is the
     * only outbound seam; `banner` never invokes it.
     */
    fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        call: (List<String>) -> Int,
    ): Int {
        val head = tokens.firstOrNull()?.lowercase(Locale.ROOT)
        if (head != "panic") return refuse(io, theme, UNKNOWN_SUB)
        return when (tokens.getOrNull(1)?.lowercase(Locale.ROOT)) {
            "send" -> send(tokens, io, theme, call)
            "banner" -> banner(tokens, io, theme)
            else -> refuse(io, theme, UNKNOWN_SUB)
        }
    }

    /**
     * Trim, collapse control characters and whitespace, mask a full pin and cap
     * at the wire core's own note bound. A blank note becomes [fallback]; a
     * longer note is truncated, never rejected.
     */
    fun normalizeNote(raw: String?, fallback: String = DEFAULT_NOTE): String {
        val collapsed = buildString {
            raw?.forEach { ch ->
                append(if (ch.isISOControl()) ' ' else ch)
            }
        }.let { SPACE.replace(it.trim(), " ") }
        val masked = PIN.replace(collapsed, ShellRedact.MASK)
        val noVersion = VERSION_CLAIM.replace(masked, ShellRedact.MASK)
        val safe = if (SGR_REMNANT.containsMatchIn(noVersion)) ShellRedact.MASK else noVersion
        return safe.take(PanicCore.MAX_TEXT_CHARS).trim().ifBlank { fallback }
    }

    /** Fixed result copy. 200 is accepted and quietly deduplicated, never a delivery claim. */
    fun resultLines(status: Int): List<String> = if (status == 0) {
        listOf("panic check-in accepted (200)", "informational only; no remote action reported")
    } else {
        listOf(NOT_ACCEPTED)
    }

    /**
     * Pure banner projection. [qrKnown] contains only fingerprints learned
     * through QR pairing; an origin is attributed only when one of those values
     * matches it. The relay's `senderFp` is shown as `via` and is never named
     * as the author, so "from" and "via" never carry the same identity.
     */
    fun bannerLines(alert: PanicAlert, qrKnown: Collection<String> = emptyList()): List<PanicBannerLine> {
        val known = qrKnown.map { it.trim().uppercase(Locale.ROOT) }
            .filter { it.length >= MIN_FP_CHARS && it.all(::isHex) }
        val sender = prefix(alert.senderFp)
        val originSource = alert.originFp.ifBlank { alert.senderFp }
        val origin = prefix(originSource)
        val authorKnown = known.any { k ->
            val full = originSource.trim().uppercase(Locale.ROOT)
            full == k || full.startsWith(k)
        }
        // The prefix is an unverified identifier, never an alias or a trust
        // claim. The relay's senderFp appears only on the RELAY line, so the
        // author slot and the via slot never name the same identity.
        val who = if (authorKnown) "known origin $origin" else "unknown origin $origin"

        val lines = ArrayList<PanicBannerLine>(4)
        lines += PanicBannerLine(PanicBannerStyle.HEADER, "panic alert: informational check-in from $who")
        lines += PanicBannerLine(PanicBannerStyle.BODY, noteOrEmpty(alert.text))
        if (alert.hops > 0 && sender != origin) {
            // The last hop is a relay, not the author. No forward link, no tap.
            lines += PanicBannerLine(PanicBannerStyle.RELAY, "relayed by $sender; no forwarding from the shell")
        }
        lines += PanicBannerLine(PanicBannerStyle.SAFETY, SAFETY)
        return lines
    }

    /** Render every line through the same scrub-then-style choke point. */
    fun renderBanner(
        lines: List<PanicBannerLine>,
        io: ReplIo,
        theme: Theme,
        secrets: Collection<String> = emptyList(),
    ) {
        lines.forEach { line ->
            val tone = when (line.style) {
                PanicBannerStyle.HEADER -> Tone.LABEL
                PanicBannerStyle.BODY -> Tone.VALUE
                PanicBannerStyle.RELAY -> Tone.MUTED
                PanicBannerStyle.SAFETY -> Tone.WARN
            }
            io.out(theme.renderSafe(tone, line.text, secrets))
        }
    }

    // ---- panic send -------------------------------------------------------

    private fun send(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        call: (List<String>) -> Int,
    ): Int {
        val options = parse(tokens, 2) ?: return refuse(io, theme, BAD_OPTION)
        if ("--forward" in options.flags) return refuse(io, theme, FORWARD_REFUSED)
        if ("--host-fp" in options.values) return refuse(io, theme, ANCHOR_BOUNDARY)
        val target = options.positional.firstOrNull() ?: return refuse(io, theme, NO_TARGET)
        if (options.positional.size > 1 || !safeTarget(target)) return refuse(io, theme, BAD_TARGET)

        val note = normalizeNote(options.values["--text"])
        val secrets = buildList {
            options.values["--host-fp"]?.let { add(it) }
            options.values["--text"]?.let { add(it) }
        }
        // One fresh consent decision per invocation. A prior --yes, a session
        // default, discovery and an inbound banner can never approve this send.
        if (ShellSocialGateGuard.consent(
                "panic send", io, theme, yesFlag = "--yes" in options.flags, secrets = secrets,
            ) != 0
        ) return 2

        // Canonical one-shot argv: no `send` token, no consent flag, no TLS
        // anchor the one-shot does not wire. The note is already bounded.
        val argv = listOf("panic", target, "--text", note)
        val status = try {
            call(argv)
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError) throw failure
            1
        }
        resultLines(status).forEach(io.out)
        return if (status == 0) 0 else 3
    }

    // ---- panic banner -----------------------------------------------------

    private fun banner(tokens: List<String>, io: ReplIo, theme: Theme): Int {
        val options = parse(tokens, 2) ?: return refuse(io, theme, BAD_OPTION)
        if ("--forward" in options.flags) return refuse(io, theme, FORWARD_REFUSED)

        val sender = options.values["--fp"] ?: options.positional.firstOrNull()
            ?: return refuse(io, theme, NO_ALERT)
        if (options.positional.size > 1 || !validFp(sender)) return refuse(io, theme, BAD_ALERT)
        val origin = options.values["--origin"]?.takeIf { it.isNotBlank() } ?: sender
        if (!validFp(origin)) return refuse(io, theme, BAD_ALERT)

        val hopsRaw = options.values["--hops"]
        val hops = if (hopsRaw == null) 0 else hopsRaw.toIntOrNull()
            ?: return refuse(io, theme, BAD_HOPS)
        if (hops < 0 || hops > PanicCore.DEFAULT_MAX_HOPS) return refuse(io, theme, BAD_HOPS)

        val known = options.repeated["--known"].orEmpty().flatMap { it.split(',') }
            .map { it.trim() }.filter { it.isNotBlank() }
        if (known.any { !validFp(it) }) return refuse(io, theme, BAD_ALERT)

        val alert = PanicAlert(
            id = "shell-banner",
            senderFp = sender.uppercase(Locale.ROOT),
            sentMs = 0L,
            text = options.values["--note"].orEmpty(),
            hops = hops,
            originFp = origin.uppercase(Locale.ROOT),
        )
        val secrets = listOf(sender, origin) + known
        renderBanner(bannerLines(alert, known), io, theme, secrets)
        return 0
    }

    // ---- shared parsing ---------------------------------------------------

    private class Options {
        val values = LinkedHashMap<String, String>()
        val repeated = LinkedHashMap<String, MutableList<String>>()
        val flags = HashSet<String>()
        val positional = ArrayList<String>()
    }

    /** Strict, bounded flag parse. An unknown flag or a missing value refuses. */
    private fun parse(tokens: List<String>, from: Int): Options? {
        val options = Options()
        var i = from
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token.startsWith("--") -> {
                    val inline = token.contains('=')
                    val name = if (inline) token.substringBefore('=') else token
                    when (name) {
                        in VALUE_FLAGS -> {
                            val value = if (inline) token.substringAfter('=') else tokens.getOrNull(i + 1)
                            if (value.isNullOrEmpty() || (!inline && value.startsWith("--"))) return null
                            options.values[name] = value
                            options.repeated.getOrPut(name) { ArrayList() }.add(value)
                            if (!inline) i++
                        }
                        in BOOL_FLAGS -> {
                            if (inline) return null
                            options.flags += name
                        }
                        else -> return null
                    }
                }
                token.startsWith("-") -> return null
                else -> options.positional += token
            }
            i++
        }
        return options
    }

    private fun safeTarget(raw: String): Boolean =
        raw.length <= MAX_TARGET_CHARS && raw.isNotBlank() && raw.none { it.isISOControl() }

    private fun validFp(raw: String): Boolean =
        raw.length in MIN_FP_CHARS..64 && raw.all(::isHex)

    private fun isHex(ch: Char): Boolean = ch in '0'..'9' || ch in 'A'..'F' || ch in 'a'..'f'

    private fun prefix(fp: String): String = ShellRedact.shortFp(fp).ifBlank { "unknown" }

    private fun noteOrEmpty(raw: String): String {
        val note = normalizeNote(raw, fallback = "")
        return if (note.isEmpty()) "(no note)" else note
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.render(Tone.WARN, body))
        return 2
    }
}
