package app.flit.share.harness.shell

import app.flit.share.TrustGate
import java.util.Locale
import java.util.WeakHashMap

/**
 * Trust, gate and pairing surface of the interactive shell.
 *
 * This is a presentation/routing layer only. It never opens a socket, writes a
 * file, calls `exitProcess` or reimplements `TrustGate`: gate semantics are
 * consulted from rosters held in this process and the one pairing route is
 * handed to the injected [call] as an argv list. The only values that ever
 * cross that seam are an explicit circle id, a hidden invite and a typed
 * 64-hex host fingerprint. No gate flag is ever added to a `host` argv and no
 * scan or transfer path touches gate state here -- a discovery announcement is
 * never promoted to a trust pin.
 *
 * Gate settings are shell-local display state, keyed by [Session] identity.
 * `DownloadCli.host` hardcodes its prepare gates off, so enabling a gate in
 * this shell records the choice and prints that boundary; it does not claim
 * that the host has been reconfigured. Both gates on additionally require the
 * same fingerprint in both rosters, not merely two non-empty lists.
 *
 * All output goes through [Theme.renderSafe]: secrets are registered before
 * rendering, so neither an invite, a host fingerprint nor a session secret can
 * reach a sink. Plain rendering emits no ESC byte and no full pin.
 */
object ShellTrustCommands {

    private const val GROUP = "Operator"
    private const val MAX_VALUE = 4096
    private const val MAX_INVITE = 256
    private const val MAX_CIRCLE = 64

    // Fixed refusals. None carries a caller token, an invite, a fingerprint,
    // a version, a slogan or a terminal escape byte.
    private const val UNKNOWN_COMMAND = "unknown trust command"
    private const val BAD_OPTION = "invalid trust option"
    private const val BAD_FINGERPRINT = "invalid fingerprint"
    private const val EMPTY_ROSTER = "roster is empty; gate not enabled"
    private const val NO_COMMON = "no shared fingerprint; gate not enabled"
    private const val BAD_CIRCLE = "invalid circle id"
    private const val BAD_HOST = "invalid host"
    private const val BAD_INVITE = "invalid invite"
    private const val BAD_ANCHOR = "invalid TLS anchor"
    private const val NO_HIDDEN = "hidden input unavailable; nothing paired"
    private const val CANCELLED = "cancelled; nothing paired"
    private const val DECLINED = "cancelled; nothing paired"
    private const val CONSENT_REQUIRED = "confirmation required; nothing paired"
    private const val PAIR_FAILED = "pair failed"
    private const val PAIRED = "pair request handed off"

    private const val ROSTER_UPDATED = "roster updated"
    private const val GATE_UPDATED = "gate updated"
    private const val GATE_BOUNDARY =
        "gate settings stay shell-local; host prepare gates remain off"

    private val VALUE_FLAGS = setOf("--circle", "--invite", "--host-fp", "--host", "--pinned", "--known")
    private val SWITCH_FLAGS = setOf("--yes", "--only-trusted", "--qr-only", "--both")
    private val GATE_FLAGS = setOf("--only-trusted", "--qr-only", "--both", "--pinned", "--known")

    /** Per-session settings. No static global gate is shared between shells. */
    private class TrustState {
        // The same two-flag shape TrustGate already defines; both off by default.
        var config: TrustGate.Config = TrustGate.Config()
        val pinned: LinkedHashSet<String> = LinkedHashSet()
        val known: LinkedHashSet<String> = LinkedHashSet()
    }

    private val states = WeakHashMap<Session, TrustState>()

    /** The exact trust surface, in registration order. No aliases. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "gates",
            group = GROUP,
            helpLine = "show or change prepare gate settings",
            detail = "Show both prepare gates, off by default. Enabling onlyTrusted needs a pinned roster; enabling qrOnly needs a QR-known roster; both need one fingerprint in each. Settings stay shell-local: no gate flag is injected into the host and no scan or transfer enables a gate.",
        ),
        CommandSpec(
            name = "trust",
            group = GROUP,
            helpLine = "manage pinned and QR-known rosters",
            detail = "Add, remove or list typed fingerprints in the pinned and QR-known rosters. Only a canonical 64-hex value is accepted; an announced fingerprint is never trusted. Writes need explicit confirmation and never echo the value.",
        ),
        CommandSpec(
            name = "pair",
            group = GROUP,
            helpLine = "join a circle with a hidden invite and pin",
            detail = "Guided invite and host fingerprint prompts use hidden input; a typed --yes or a TTY answer is required before the one-shot circle join argv reaches the injected seam. No gate flag is added and no value is displayed.",
        ),
    )

    /**
     * Route one already-tokenised command. Returns 0 on success, the injected
     * result for a completed pair, 1 for a seam failure and 2 on any refusal.
     * No refusal repeats a caller token or a secret.
     */
    fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        call: (List<String>) -> Int,
    ): Int {
        val secrets = session.secrets().toSet()
        val command = tokens.firstOrNull()?.lowercase(Locale.ROOT)
            ?: return refuse(io, theme, UNKNOWN_COMMAND, secrets)
        return when (command) {
            "gates" -> gates(tokens, io, theme, session, secrets)
            "trust" -> trust(tokens, io, theme, session, secrets)
            "pair" -> pair(tokens, io, theme, call, secrets)
            else -> refuse(io, theme, UNKNOWN_COMMAND, secrets)
        }
    }

    private fun gates(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        secrets: Set<String>,
    ): Int {
        val parsed = parse(tokens)
        if (parsed.bad || parsed.values.isNotEmpty()) return refuse(io, theme, BAD_OPTION, secrets)
        val state = state(session)
        when (val action = parsed.positional.getOrNull(0)?.lowercase(Locale.ROOT)) {
            null -> {
                display(io, theme, state, secrets)
                return 0
            }
            "on" -> {
                val target = gateTarget(parsed)
                    ?: return refuse(io, theme, BAD_OPTION, secrets)
                when (target) {
                    "only-trusted" -> {
                        if (state.pinned.isEmpty()) return refuse(io, theme, EMPTY_ROSTER, secrets)
                        state.config = state.config.copy(onlyTrusted = true)
                    }
                    "qr-only" -> {
                        if (state.known.isEmpty()) return refuse(io, theme, EMPTY_ROSTER, secrets)
                        state.config = state.config.copy(qrOnly = true)
                    }
                    "both" -> {
                        if (state.pinned.isEmpty() || state.known.isEmpty()) {
                            return refuse(io, theme, EMPTY_ROSTER, secrets)
                        }
                        // Two non-empty lists are not enough: the same
                        // fingerprint must be present in both of them.
                        if (state.pinned.none { it in state.known }) {
                            return refuse(io, theme, NO_COMMON, secrets)
                        }
                        state.config = TrustGate.Config(onlyTrusted = true, qrOnly = true)
                    }
                    else -> return refuse(io, theme, BAD_OPTION, secrets)
                }
            }
            "off" -> {
                when (gateTarget(parsed) ?: "both") {
                    "only-trusted" -> state.config = state.config.copy(onlyTrusted = false)
                    "qr-only" -> state.config = state.config.copy(qrOnly = false)
                    "both" -> state.config = TrustGate.Config()
                    else -> return refuse(io, theme, BAD_OPTION, secrets)
                }
            }
            else -> return refuse(io, theme, BAD_OPTION, secrets)
        }
        emit(io, theme, Tone.SUCCESS, GATE_UPDATED, secrets)
        display(io, theme, state, secrets)
        return 0
    }

    private fun display(
        io: ReplIo,
        theme: Theme,
        state: TrustState,
        secrets: Set<String>,
    ) {
        val trusted = if (state.config.onlyTrusted) "on" else "off"
        val qr = if (state.config.qrOnly) "on" else "off"
        emit(io, theme, Tone.VALUE, "onlyTrusted=$trusted qrOnly=$qr", secrets)
        // Counts only: a full pin is never rendered, even in colour mode.
        emit(io, theme, Tone.VALUE, "pinned=${state.pinned.size} known=${state.known.size}", secrets)
        emit(io, theme, Tone.MUTED, GATE_BOUNDARY, secrets)
    }

    private fun trust(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        secrets: Set<String>,
    ): Int {
        val parsed = parse(tokens)
        if (parsed.bad) return refuse(io, theme, BAD_OPTION, secrets)
        val state = state(session)
        return when (parsed.positional.getOrNull(0)?.lowercase(Locale.ROOT)) {
            "list" -> listRoster(parsed, io, theme, state, secrets)
            "add" -> writeRoster(parsed, io, theme, state, secrets, add = true)
            "remove" -> writeRoster(parsed, io, theme, state, secrets, add = false)
            else -> refuse(io, theme, BAD_OPTION, secrets)
        }
    }

    private fun listRoster(
        parsed: Parsed,
        io: ReplIo,
        theme: Theme,
        state: TrustState,
        secrets: Set<String>,
    ): Int {
        val selector = parsed.positional.getOrNull(1)?.lowercase(Locale.ROOT)
        if (selector != null && selector != "pinned" && selector != "known") {
            return refuse(io, theme, BAD_OPTION, secrets)
        }
        val showPinned = selector == null || selector == "pinned"
        val showKnown = selector == null || selector == "known"
        if (showPinned) {
            emit(io, theme, Tone.VALUE, "pinned=${state.pinned.size}", secrets)
            state.pinned.sorted().forEach { emit(io, theme, Tone.PLAIN, "  ${short(it)}", secrets) }
        }
        if (showKnown) {
            emit(io, theme, Tone.VALUE, "known=${state.known.size}", secrets)
            state.known.sorted().forEach { emit(io, theme, Tone.PLAIN, "  ${short(it)}", secrets) }
        }
        return 0
    }

    private fun writeRoster(
        parsed: Parsed,
        io: ReplIo,
        theme: Theme,
        state: TrustState,
        secrets: Set<String>,
        add: Boolean,
    ): Int {
        val named = parsed.positional.getOrNull(1)?.lowercase(Locale.ROOT)
        val kind = when {
            named == "pinned" || named == "known" -> named
            parsed.values.containsKey("--known") -> "known"
            parsed.values.containsKey("--pinned") -> "pinned"
            else -> "pinned"
        }
        val raw = when {
            kind == "known" && parsed.values.containsKey("--known") -> parsed.values["--known"]
            kind == "pinned" && parsed.values.containsKey("--pinned") -> parsed.values["--pinned"]
            named == "pinned" || named == "known" -> parsed.positional.getOrNull(2)
            else -> parsed.positional.getOrNull(1)
        }
        val fp = raw?.let(::canonicalFp) ?: return refuse(io, theme, BAD_FINGERPRINT, secrets)
        val withFp = secrets + fp
        // Roster writes are PRIVILEGED in the closed tier table: a TTY answer is
        // mandatory and a typed --yes off a TTY never substitutes for it.
        if (ShellSocialGateGuard.consent(
            "trust", io, theme,
            yesFlag = parsed.switches.contains("--yes"),
            secrets = withFp,
        ) != 0) return 2

        val roster = if (kind == "pinned") state.pinned else state.known
        if (add) roster.add(fp) else roster.remove(fp)
        emit(io, theme, Tone.SUCCESS, ROSTER_UPDATED, withFp)
        emit(io, theme, Tone.VALUE, "$kind=${roster.size}", withFp)
        return 0
    }

    private fun pair(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        call: (List<String>) -> Int,
        secrets: Set<String>,
    ): Int {
        val parsed = parse(tokens)
        if (parsed.bad || hasGateFlag(tokens) ||
            parsed.switches.any { it != "--yes" }
        ) return refuse(io, theme, BAD_OPTION, secrets)

        val id = (parsed.positional.getOrNull(0)?.trim()
            ?: parsed.values["--circle"]?.trim())
            ?: return refuse(io, theme, BAD_CIRCLE, secrets)
        if (!validCircle(id)) return refuse(io, theme, BAD_CIRCLE, secrets)

        val host = parsed.values["--host"]?.trim()?.takeIf { it.isNotEmpty() }
        if (host != null && !validHost(host)) return refuse(io, theme, BAD_HOST, secrets)

        val inviteFlag = parsed.values["--invite"]
        val pinFlag = parsed.values["--host-fp"]
        // A TTY echoes io.readLine(); a hidden prompt must never use it.
        // Fail closed before any prompt or seam call when no hidden sink exists.
        if (theme.interactive && io.readSecret == null &&
            (inviteFlag == null || pinFlag == null)
        ) return cancel(io, theme, NO_HIDDEN, secrets)

        val flagged = secrets + listOfNotNull(inviteFlag, pinFlag).filter { it.isNotBlank() }
        val invite = inviteFlag ?: ask(io, theme, "invite", flagged)
            ?: return cancel(io, theme, CANCELLED, flagged)
        if (!validInvite(invite)) return refuse(io, theme, BAD_INVITE, flagged)

        val pin = pinFlag ?: ask(io, theme, "TLS anchor", flagged)
            ?: return cancel(io, theme, CANCELLED, flagged)
        val anchor = canonicalFp(pin) ?: return refuse(io, theme, BAD_ANCHOR, flagged)
        val allSecrets = flagged + invite + anchor

        if (!consent(
            io, theme, parsed.switches.contains("--yes"),
            "join this circle with this host?", DECLINED, CONSENT_REQUIRED, allSecrets,
        )) return 2

        // Allowlisted argv only: no gate flag, no shell-only option and no
        // caller token can reach the one-shot seam through this route.
        val argv = ArrayList<String>(10).apply {
            add("circle"); add("join")
            add("--circle"); add(id)
            add("--invite"); add(invite)
            add("--host-fp"); add(anchor)
            if (host != null) { add("--host"); add(host) }
        }
        val result = try {
            call(argv)
        } catch (failure: Exception) {
            // Never relay a failure message: it may carry a path or a token.
            emit(io, theme, Tone.ERROR, PAIR_FAILED, allSecrets)
            return 1
        }
        emit(
            io, theme,
            if (result == 0) Tone.SUCCESS else Tone.ERROR,
            if (result == 0) PAIRED else PAIR_FAILED,
            allSecrets,
        )
        return result
    }

    /** Hidden input through [ReplIo.readSecret] when available; piped fallback otherwise. */
    private fun ask(
        io: ReplIo,
        theme: Theme,
        label: String,
        secrets: Set<String>,
    ): String? {
        if (theme.interactive && io.readSecret == null) return null
        emit(io, theme, Tone.LABEL, "$label:", secrets)
        val chars = io.readSecret?.invoke(label) ?: return io.readLine()?.trim()
        return try {
            String(chars).trim()
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun consent(
        io: ReplIo,
        theme: Theme,
        yesFlag: Boolean,
        question: String,
        declinedBody: String,
        requiredBody: String,
        secrets: Set<String>,
    ): Boolean {
        if (!theme.interactive) {
            // A pipe cannot answer a prompt: only a typed --yes is consent.
            if (yesFlag) return true
            emit(io, theme, Tone.WARN, requiredBody, secrets)
            return false
        }
        emit(io, theme, Tone.LABEL, "$question [y/N]", secrets)
        val answer = io.readLine()?.trim()?.lowercase(Locale.ROOT)
        if (answer == "y" || answer == "yes") return true
        emit(io, theme, Tone.WARN, declinedBody, secrets)
        return false
    }

    private fun state(session: Session): TrustState = synchronized(states) {
        states.getOrPut(session) { TrustState() }
    }

    /** Scrub first, then style: peer-supplied or secret data never injects SGR. */
    private fun emit(io: ReplIo, theme: Theme, tone: Tone, text: String, secrets: Set<String>) {
        io.out(theme.renderSafe(tone, text, secrets))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String, secrets: Set<String>): Int {
        io.err(theme.renderSafe(Tone.WARN, body, secrets))
        return 2
    }

    private fun cancel(io: ReplIo, theme: Theme, body: String, secrets: Set<String>): Int {
        emit(io, theme, Tone.WARN, body, secrets)
        return 2
    }

    /** Parse flags without ever echoing a rejected token. */
    private fun parse(tokens: List<String>): Parsed {
        val positional = ArrayList<String>()
        val values = LinkedHashMap<String, String>()
        val switches = HashSet<String>()
        var bad = false
        var i = 1
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token in SWITCH_FLAGS -> switches.add(token)
                token.startsWith("--") -> {
                    val eq = token.indexOf('=')
                    if (eq >= 0) {
                        val key = token.substring(0, eq)
                        if (key !in VALUE_FLAGS) bad = true
                        else values.putIfAbsent(key, token.substring(eq + 1))
                    } else {
                        if (token !in VALUE_FLAGS) {
                            bad = true
                        } else {
                            val value = tokens.getOrNull(i + 1)
                            if (value == null || value.startsWith("--")) bad = true
                            else {
                                values.putIfAbsent(token, value)
                                i++ // consume the value; it is not a positional token
                            }
                        }
                    }
                }
                else -> positional.add(token)
            }
            i++
        }
        return Parsed(positional, values, switches, bad)
    }

    private fun gateTarget(parsed: Parsed): String? =
        parsed.positional.getOrNull(1)?.lowercase(Locale.ROOT)
            ?: when {
                parsed.switches.contains("--only-trusted") -> "only-trusted"
                parsed.switches.contains("--qr-only") -> "qr-only"
                parsed.switches.contains("--both") -> "both"
                else -> null
            }

    private fun hasGateFlag(tokens: List<String>): Boolean = tokens.any { token ->
        GATE_FLAGS.any { flag -> token == flag || token.startsWith("$flag=") }
    }

    private fun canonicalFp(raw: String): String? = raw.trim().takeIf(::is64Hex)?.uppercase(Locale.ROOT)

    private fun short(fp: String): String =
        ShellRedact.shortFp(fp).take(TrustGate.CODE_CHARS)

    private fun is64Hex(value: String): Boolean =
        value.length == TrustGate.MIN_FINGERPRINT_CHARS &&
            value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun validCircle(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_CIRCLE && value[0] != '-' &&
            value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }

    private fun validHost(value: String): Boolean =
        value.length <= MAX_VALUE && !value.any { it.isISOControl() || it.isWhitespace() } &&
            !value.startsWith("flit://", ignoreCase = true) &&
            value.count { it == ':' } <= 1 &&
            (value.contains(':').not() || run {
                val port = value.substringAfterLast(':')
                port.isNotEmpty() && port.length <= 5 && port.all { it in '0'..'9' } &&
                    (port.toIntOrNull() ?: 0) in 1..65_535
            })

    private fun validInvite(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_INVITE &&
            !value.any { it.isISOControl() || it.isWhitespace() } &&
            !value.startsWith("flit://", ignoreCase = true)

    private data class Parsed(
        val positional: List<String>,
        val values: Map<String, String>,
        val switches: Set<String>,
        val bad: Boolean,
    )
}
