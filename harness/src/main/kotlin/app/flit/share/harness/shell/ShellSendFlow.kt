package app.flit.share.harness.shell

import java.util.Locale

/**
 * Guided `send` and bounded `serve` for the interactive shell.
 *
 * This is a presentation/routing layer only. It never opens a socket, expands a
 * path, starts a listener, writes a trust pin, changes an auto-accept setting or
 * calls `exitProcess`. The single injected [send] seam is the only way bytes can
 * be produced, and it is reached only after explicit consent.
 *
 * Vocabulary follows the settled transfer decision:
 *  - `--pin` supplies an **offer code** (appended as `?pin=` by the receiver and
 *    verified by nobody). Help calls it `offerCode`. It is passed as the
 *    [send] callback's `offerCode` argument.
 *  - `--host-fp` supplies the TLS **anchor** (`expectServerFp`). It is passed as
 *    the callback's `pin` argument. An announced fingerprint from discovery is
 *    never a valid anchor; this command only accepts a typed 64-hex value.
 *
 * Both values are sensitive: neither is ever echoed to an output sink. The four
 * guided prompts map, in order, to the four callback arguments:
 * peer -> target, file -> files, offerCode -> offerCode, pin -> anchor. EOF at a
 * required prompt cancels; EOF at an optional prompt means "none".
 *
 * Consent is a single EXCHANGE-tier choke point shared by both commands: a TTY
 * requires an affirmative answer; a non-TTY requires a typed `--yes`. EOF or a
 * negative answer cancels before any call to [send]. `serve` records a bounded
 * background-handle boundary and changes no auto-accept state; the lifecycle
 * runtime owns any real listener.
 */
object ShellSendFlow {

    private const val GROUP = "Transfer"
    private const val MAX_VALUE = 4096
    private const val MAX_CODE = 128
    private const val MAX_FILES = 64

    // Fixed refusals. None carries a caller token, a code, a fingerprint, a
    // version, a slogan or a terminal escape byte.
    private const val UNKNOWN_COMMAND = "unknown transfer command"
    private const val BAD_OPTION = "invalid transfer option"
    private const val BAD_TARGET = "invalid target"
    private const val NO_FILES = "no files selected"
    private const val BAD_FILE = "invalid file"
    private const val TOO_MANY_FILES = "too many files"
    private const val BAD_OFFER = "invalid offer code"
    private const val BAD_ANCHOR = "invalid TLS anchor"
    private const val BAD_RELAY = "invalid relay address"
    private const val BAD_RELAY_TARGET = "relay send needs a receiver fingerprint"
    private const val RELAY_UNAVAILABLE = "relay send is not available in this shell"
    private const val SEND_DECLINED = "cancelled; nothing sent"
    private const val SEND_NO_HIDDEN = "hidden input unavailable; nothing sent"
    private const val SERVE_DECLINED = "cancelled; no listener started"
    private const val SEND_REQUIRED = "confirmation required; nothing sent"
    private const val SERVE_REQUIRED = "confirmation required; no listener started"
    private const val SEND_FAILED = "send failed"
    private const val SEND_DONE = "send finished"
    private const val SERVE_HANDLE = "serve handle: bounded helper owned by the lifecycle runtime"
    private const val SERVE_BOUNDARY = "no auto-accept change; this command starts no listener"
    private const val SERVE_STARTED = "serve started; nearby devices can find this box"
    private const val SERVE_FAILED = "serve failed"
    private const val SERVE_STOPPED = "serve stopped; child sockets may stay bound until JVM exit"

    /** The exact transfer surface, in registration order. No aliases. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "send",
            group = GROUP,
            helpLine = "send files to a peer",
            detail = "Guided peer, file, offerCode and TLS anchor prompts; --pin sets the offerCode, --host-fp sets the TLS anchor. For a peer on another network, --relay host:port --token T sends through a self-hosted blind pairer; the peer is then named by its 64-hex fingerprint, which is also the TLS anchor unless --host-fp overrides it. Relay is opt-in and last. Requires explicit consent and never sends automatically.",
        ),
        CommandSpec(
            name = "serve",
            group = GROUP,
            helpLine = "serve files to a peer",
            detail = "Requires explicit consent, then starts one bounded background serve helper that announces this box to nearby devices. --dir, --port, --alias and --hidden are forwarded. No auto-accept setting changes; exit stops the helper.",
        ),
    )

    /**
     * Route one already-tokenised command. Returns the injected [send] result on
     * a completed send, 0 when the serve boundary is recorded, and 2 on any
     * refusal (unknown command, bad option/input, missing consent or EOF).
     */
    suspend fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        send: (target: String, files: List<String>, offerCode: String?, pin: String?) -> Int,
        relaySend: ((fp: String, files: List<String>, pin: String?, relay: String, token: String?) -> Int)? = null,
        serveStart: ((argv: List<String>) -> Int)? = null,
        serveStatus: (() -> String)? = null,
        serveStop: (() -> Unit)? = null,
    ): Int {
        val command = tokens.firstOrNull()?.let(::canonical)
            ?: return refuse(io, theme, UNKNOWN_COMMAND)
        return when (command) {
            "send" -> sendFlow(tokens, io, theme, session, send, relaySend)
            "serve" -> serveFlow(tokens, io, theme, session, serveStart, serveStatus, serveStop)
            else -> refuse(io, theme, UNKNOWN_COMMAND)
        }
    }

    private suspend fun sendFlow(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        send: (target: String, files: List<String>, offerCode: String?, pin: String?) -> Int,
        relaySend: ((fp: String, files: List<String>, pin: String?, relay: String, token: String?) -> Int)?,
    ): Int {
        val options = parse(tokens)
        if (options.badOption) return refuse(io, theme, BAD_OPTION)
        // The relay token is sensitive even though it is supplied as a flag:
        // register it before any sink can render a line in this flow.
        val secrets = session.secrets().toSet() + listOfNotNull(options.relayToken)

        // Peer. A remembered target is a UI value already sanitised by Session;
        // an absent one is asked for, and EOF cancels without sending. On a
        // relay route the peer is a canonical fingerprint, never a discovered
        // address and never announced trust.
        val relay = options.relayFlag
        val promptLabel = if (relay == null) "peer (host:port)" else "receiver fingerprint"
        val targetRaw = options.positional.getOrNull(0)
            ?: session.state.currentTarget
            ?: ask(io, theme, promptLabel, hidden = false, secrets)
            ?: return cancel(io, theme, SEND_DECLINED, secrets)
        val target = targetRaw.trim()
        if (relay != null) {
            if (!is64Hex(target)) return refuse(io, theme, BAD_RELAY_TARGET)
            if (!validRelay(relay) || (options.relayToken != null && !safeValue(options.relayToken!!, MAX_CODE))) {
                return refuse(io, theme, BAD_RELAY)
            }
        } else if (!validTarget(target)) return refuse(io, theme, BAD_TARGET)

        // Files. One positional or one guided path; the cap is applied before
        // the injected seam is called, so nothing is enumerated on refusal.
        val fileInputs = if (options.positional.size > 1) {
            options.positional.drop(1)
        } else {
            val answer = ask(io, theme, "file path", hidden = false, secrets)
                ?: return cancel(io, theme, SEND_DECLINED, secrets)
            if (answer.isBlank()) emptyList() else listOf(answer)
        }
        if (fileInputs.isEmpty()) return refuse(io, theme, NO_FILES)
        if (fileInputs.size > MAX_FILES) return refuse(io, theme, TOO_MANY_FILES)
        val files = fileInputs.map { it.trim() }
        if (files.any { !safeValue(it, MAX_VALUE) }) return refuse(io, theme, BAD_FILE)

        // A TTY echoes io.readLine(), so it must never collect the offer code or
        // the TLS anchor. When a hidden prompt is actually needed and the sink
        // has no hidden-input seam, fail closed before any prompt or seam call.
        // A flag-driven send supplies both values and needs no hidden prompt,
        // so it is unaffected. Non-TTY keeps the line-reader fallback below.
        if (theme.interactive && io.readSecret == null &&
            (options.offerFlag == null || options.anchorFlag == null)
        ) return cancel(io, theme, SEND_NO_HIDDEN, secrets)

        // Offer code and TLS anchor. Both are optional and use hidden input when
        // the sink supports it. An empty answer, or EOF on the optional prompt,
        // means "none" -- that is what lets a piped, flag-driven send proceed.
        val offerRaw = options.offerFlag
            ?: ask(io, theme, "offerCode (optional)", hidden = true, secrets)
        val offerCode = offerRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (offerCode != null &&
            (!safeValue(offerCode, MAX_CODE) || offerCode.any { it.isWhitespace() })
        ) return refuse(io, theme, BAD_OFFER)

        val anchorRaw = options.anchorFlag
            ?: ask(io, theme, "TLS anchor (optional)", hidden = true, secrets)
        val anchor = anchorRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (anchor != null && !is64Hex(anchor)) return refuse(io, theme, BAD_ANCHOR)
        // On a relay route the receiver fingerprint is the TLS anchor unless a
        // canonical --host-fp was typed explicitly.
        val relayAnchor = anchor ?: target.takeIf { relay != null }

        if (!exchangeConsent(
            io, theme, options.yes, "send files to this peer?", SEND_DECLINED, SEND_REQUIRED, secrets,
        )) return 2

        val result = try {
            if (relay != null) {
                if (relaySend == null) {
                    emit(io, theme, Tone.WARN, RELAY_UNAVAILABLE, secrets)
                    return 2
                }
                relaySend(target, files, relayAnchor, relay, options.relayToken)
            } else send(target, files, offerCode, anchor)
        } catch (failure: Exception) {
            // Never relay a failure message: it may carry a path, a URI or a code.
            emit(io, theme, Tone.ERROR, SEND_FAILED, secrets)
            return 1
        }
        emit(
            io, theme,
            if (result == 0) Tone.SUCCESS else Tone.ERROR,
            if (result == 0) SEND_DONE else SEND_FAILED,
            secrets,
        )
        return result
    }

    private fun serveFlow(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        serveStart: ((argv: List<String>) -> Int)?,
        serveStatus: (() -> String)?,
        serveStop: (() -> Unit)?,
    ): Int {
        val verb = tokens.getOrNull(1)?.lowercase(Locale.ROOT)
        if (verb == "status") {
            emit(io, theme, Tone.VALUE, serveStatus?.invoke() ?: SERVE_HANDLE, emptySet())
            return 0
        }
        if (verb == "stop") {
            serveStop?.invoke()
            emit(io, theme, Tone.MUTED, SERVE_STOPPED, emptySet())
            return 0
        }
        // Fold only the one-shot serve flags we understand. Nothing is expanded
        // or rewritten into an action; an unknown flag is ignored, never echoed.
        val argv = ArrayList<String>()
        argv += "serve"
        var yes = false
        var i = 1
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token == "--yes" -> yes = true
                token == "--hidden" -> argv += token
                token == "--dir" || token == "--dest" || token == "--port" || token == "--alias" -> {
                    val value = tokens.getOrNull(i + 1)
                    if (value.isNullOrEmpty() || value.length > MAX_VALUE ||
                        value.any { it.isISOControl() }
                    ) return refuse(io, theme, BAD_OPTION)
                    argv += if (token == "--dest") "--dir" else token
                    argv += value
                    i++
                }
                token.startsWith("--") -> Unit
            }
            i++
        }
        val secrets = session.secrets().toSet()
        if (!exchangeConsent(
            io, theme, yes, "allow incoming transfers?", SERVE_DECLINED, SERVE_REQUIRED, secrets,
        )) return 2
        if (serveStart == null) {
            emit(io, theme, Tone.VALUE, SERVE_HANDLE, secrets)
            emit(io, theme, Tone.MUTED, SERVE_BOUNDARY, secrets)
            return 0
        }
        val status = try {
            serveStart(argv)
        } catch (_: Exception) {
            return 2
        }
        emit(
            io, theme,
            if (status == 0) Tone.SUCCESS else Tone.ERROR,
            if (status == 0) SERVE_STARTED else SERVE_FAILED,
            secrets,
        )
        return status
    }

    /** One EXCHANGE-tier consent choke point for both commands. */
    private fun exchangeConsent(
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

    /**
     * Ask one guided question. Hidden values go through [ReplIo.readSecret]
     * when provided and the char array is wiped immediately; the entered value
     * is never written to either sink. On an interactive terminal a hidden value
     * is never routed through [ReplIo.readLine], which would echo it; [sendFlow]
     * fails closed before asking in that case. The early return here is a hard
     * backstop so no future caller can reintroduce the echo.
     */
    private fun ask(
        io: ReplIo,
        theme: Theme,
        label: String,
        hidden: Boolean,
        secrets: Set<String>,
    ): String? {
        if (hidden && theme.interactive && io.readSecret == null) return null
        emit(io, theme, Tone.LABEL, "$label:", secrets)
        val value = if (hidden && io.readSecret != null) {
            val chars = io.readSecret!!(label)
            if (chars == null) null
            else try {
                String(chars)
            } finally {
                chars.fill('\u0000')
            }
        } else {
            io.readLine()
        }
        return value?.trim()
    }

    /** Scrub first, then style, so peer-supplied text can never inject SGR. */
    private fun emit(io: ReplIo, theme: Theme, tone: Tone, text: String, secrets: Set<String>) {
        io.out(theme.renderSafe(tone, text, secrets))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.renderSafe(Tone.WARN, body, emptySet()))
        return 2
    }

    private fun cancel(io: ReplIo, theme: Theme, body: String, secrets: Set<String>): Int {
        emit(io, theme, Tone.WARN, body, secrets)
        return 2
    }

    /** Tokenise flags without ever echoing a rejected token. */
    private fun parse(tokens: List<String>): Options {
        val positional = ArrayList<String>()
        var offer: String? = null
        var anchor: String? = null
        var relay: String? = null
        var relayToken: String? = null
        var yes = false
        var bad = false
        var i = 1
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token == "--yes" -> yes = true
                token == "--pin" || token == "--host-fp" || token == "--relay" ||
                    token == "--token" || token == "--dir" || token == "--dest" || token == "--port" -> {
                    val value = tokens.getOrNull(i + 1)
                    if (value == null) {
                        bad = true
                    } else {
                        when (token) {
                            "--pin" -> if (offer == null) offer = value
                            "--host-fp" -> if (anchor == null) anchor = value
                            "--relay" -> if (relay == null) relay = value
                            "--token" -> if (relayToken == null) relayToken = value
                            // --dir/--dest/--port are accepted and ignored:
                            // serve records a boundary and starts no listener.
                        }
                        i++ // consume the value; it is not a positional token
                    }
                }
                token.startsWith("--pin=") -> {
                    val value = token.substring("--pin=".length)
                    if (offer == null) offer = value
                }
                token.startsWith("--host-fp=") -> {
                    val value = token.substring("--host-fp=".length)
                    if (anchor == null) anchor = value
                }
                token.startsWith("--relay=") -> {
                    val value = token.substring("--relay=".length)
                    if (relay == null) relay = value
                }
                token.startsWith("--token=") -> {
                    val value = token.substring("--token=".length)
                    if (relayToken == null) relayToken = value
                }
                token.startsWith("--dir=") || token.startsWith("--dest=") ||
                    token.startsWith("--port=") -> Unit // accepted, not used here
                token.startsWith("--") -> Unit // unknown flag: ignore, never echo
                else -> positional.add(token)
            }
            i++
        }
        return Options(positional, offer, anchor, relay, relayToken, yes, bad)
    }

    private data class Options(
        val positional: List<String>,
        val offerFlag: String?,
        val anchorFlag: String?,
        val relayFlag: String?,
        val relayToken: String?,
        val yes: Boolean,
        val badOption: Boolean,
    )

    /** host[:port] with a numeric, in-range port; no whitespace or URI shape. */
    private fun validTarget(value: String): Boolean {
        if (!safeValue(value)) return false
        if (value.any { it.isWhitespace() }) return false
        if (value.count { it == ':' } > 1) return false
        if (value.contains(':')) {
            val port = value.substringAfterLast(':')
            if (port.isEmpty() || port.length > 5 || !port.all { it in '0'..'9' }) return false
            val number = port.toIntOrNull() ?: return false
            if (number !in 1..65535) return false
            if (value.substringBeforeLast(':').isEmpty()) return false
        }
        return true
    }

    /** A self-hosted relay address: host:port with a numeric, in-range port. */
    private fun validRelay(value: String): Boolean {
        if (!safeValue(value, MAX_VALUE)) return false
        if (value.any { it.isWhitespace() }) return false
        val host = value.substringBeforeLast(':')
        val port = if (value.contains(':')) value.substringAfterLast(':') else ""
        if (host.isBlank() || port.isEmpty() || port.length > 5 || !port.all { it in '0'..'9' }) return false
        return port.toIntOrNull() in 1..65535
    }

    /** Bounded, control-free, non-bearer text. */
    private fun safeValue(value: String, max: Int = MAX_VALUE): Boolean =
        value.isNotEmpty() && value.length <= max &&
            !value.any { it.isISOControl() } &&
            !value.startsWith("flit://", ignoreCase = true)

    private fun is64Hex(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun canonical(token: String): String = token.lowercase(Locale.ROOT)
}
