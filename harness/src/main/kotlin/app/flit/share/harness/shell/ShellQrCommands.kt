package app.flit.share.harness.shell

import app.flit.share.Qr
import app.flit.share.QrAdd
import app.flit.share.parseAddCode
import java.util.Locale

/**
 * Positive facts about one parsed pairing code. Everything here is safe to
 * render: the fingerprint is already shortened, and the invite token, relay
 * token and raw URI never appear. This is the shell counterpart of the app's
 * confirmation projection, kept local because :harness cannot import :app.
 */
data class QrFacts(
    val host: String,
    val fingerprintPrefix: String,
    val alias: String,
    val isInvite: Boolean,
)

/** The only material a confirmed `qr add` is allowed to persist. */
data class QrPin(
    val fingerprint: String,
    val alias: String,
    val host: String,
    val port: Int,
)

/**
 * The QR-onboarding surface of the interactive shell: `qr show`, `qr scan`
 * and `qr add`.
 *
 * Boundaries, all fail-closed:
 * - Nothing here dials, announces, registers or starts a job. A scanned code
 *   is an untrusted routing instruction, not a verified peer.
 * - Only the exact `flit://add` authority is accepted; the retired `pair`
 *   authority and lookalike authorities are refused before parsing, even
 *   though the core parser is deliberately tolerant of both.
 * - A code whose `lanOnly` mark is false is refused before any pin write, so
 *   a relay name or a public address cannot turn a scan into a port probe.
 * - `qr scan` is read-only. Only `qr add` writes a pin, and only after an
 *   explicit typed `yes`. Cancellation, EOF, a wrong answer and a failing
 *   sink all leave trust state untouched.
 * - Every dynamic string reaches a sink through [Theme.renderSafe], so a
 *   token, a full fingerprint or an injected control byte cannot be printed.
 *   The QR matrix is rendered as block glyphs, never as a pasted URI.
 */
object ShellQrCommands {

    private const val GROUP = "Operator"
    private const val FP_CHARS = 12
    private const val QR_SIZE = 128
    private const val MAX_CODE_CHARS = 4 * 1024

    // Fixed refusals: none echoes the code, a token, a fingerprint or a version.
    private const val BAD_AUTHORITY = "unsupported pairing authority"
    private const val BAD_CODE = "not a Flit pairing code"
    private const val OFF_LAN = "code points outside the local network"
    private const val NO_IDENTITY = "code carries no device identity"
    private const val INVITE_BOUNDARY = "circle invite is not a device pairing"
    private const val NO_CODE = "no code to read"
    private const val NO_SELF = "no local pairing code available"
    private const val UNKNOWN_SUB = "usage: qr show | scan | add"
    private const val STORE_FAILED = "could not store pin"
    private const val RENDER_FAILED = "code too large to show"
    private const val PINNED = "device pinned"

    /** The exact QR surface, in registration order. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "qr",
            group = GROUP,
            helpLine = "show, scan or add a pairing code",
            detail = "qr show [code] renders a pairing QR. qr scan [code] inspects a pasted code without changing trust. qr add [code] pins a device only after an explicit typed yes. Only the add authority and local-network codes are accepted; circle invites are not device pairings.",
        ),
    )

    /**
     * Route one already-tokenised `qr` line. Returns 0 on success and 2 on any
     * refusal. [sink] is the only durable write seam: it is called exactly once,
     * after confirmation and never on a cancelled command. The in-memory pin is
     * written to [session] immediately after a successful sink write. Both seams
     * have inert defaults, so dispatching with default arguments performs no I/O
     * beyond the injected sinks.
     */
    fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        sink: (QrPin) -> Unit = {},
        selfCode: () -> QrAdd? = { null },
    ): Int {
        val head = tokens.firstOrNull()?.lowercase(Locale.ROOT)
        if (head != "qr") return refuse(io, theme, UNKNOWN_SUB)
        val sub = tokens.getOrNull(1)?.lowercase(Locale.ROOT)
        val args = tokens.drop(1)
        return when (sub) {
            "show" -> show(args, io, theme, selfCode)
            "scan" -> scan(args, io, theme)
            "add" -> add(args, io, theme, session, sink)
            else -> refuse(io, theme, UNKNOWN_SUB)
        }
    }

    /**
     * Pure authority check. Only `flit://add` is a pairing authority: the
     * retired `pair` verb, a userinfo trick, an explicit port, a path and a
     * lookalike host are all refused before [parseAddCode] sees the text. Case
     * is folded because the scheme and authority are case-insensitive; no
     * input throws and oversized text is refused outright.
     */
    fun isFlitAddAuthority(text: String): Boolean {
        if (text.length > MAX_CODE_CHARS) return false
        val lower = text.trim().lowercase(Locale.ROOT)
        if (!lower.startsWith("flit://")) return false
        val rest = lower.substring("flit://".length)
        val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (cut < 0) rest else rest.substring(0, cut)
        if (authority != "add") return false
        // A path changes the target: flit://add/anything is a lookalike route.
        return cut < 0 || rest[cut] != '/'
    }

    /**
     * Project a parsed code into display-safe facts. The full fingerprint,
     * invite token and relay token never enter the returned structure.
     */
    fun describe(code: QrAdd): QrFacts {
        val host = code.ip.takeIf { it.isNotBlank() }?.let { ip ->
            if (code.port > 0) "$ip:${code.port}" else ip
        } ?: code.relay?.trim()?.takeIf { it.isNotBlank() } ?: "unknown host"
        val fp = code.fingerprint.trim().uppercase(Locale.ROOT)
        return QrFacts(
            host = host,
            fingerprintPrefix = fp.take(FP_CHARS).ifBlank { "not provided" },
            alias = code.alias.trim(),
            isInvite = !code.circle.isNullOrBlank() || !code.invite.isNullOrBlank(),
        )
    }

    /**
     * `qr show [code]`. With no argument the injected [selfCode] supplies the
     * code to render. The QR is drawn as block glyphs; the URI, its token and
     * the full fingerprint are never written to a text sink.
     */
    fun show(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        selfCode: () -> QrAdd? = { null },
    ): Int {
        val raw = tokens.getOrNull(1)?.takeIf { it.isNotBlank() } ?: selfCode()?.uri()
            ?: return refuse(io, theme, NO_SELF)
        if (raw.length > MAX_CODE_CHARS) return refuse(io, theme, BAD_CODE)
        if (!isFlitAddAuthority(raw)) return refuse(io, theme, BAD_AUTHORITY)
        val code = parseAddCode(raw) ?: return refuse(io, theme, BAD_CODE)
        if (!code.lanOnly) return refuse(io, theme, OFF_LAN)

        val secrets = secretsOf(raw, code)
        val matrix = runCatching { Qr.encode(code.uri(), QR_SIZE) }.getOrNull()
            ?: return refuse(io, theme, RENDER_FAILED)
        val gray = Qr.gray(matrix)
        val width = matrix.width
        for (y in 0 until matrix.height) {
            val row = buildString(width * 2) {
                for (x in 0 until width) {
                    append(if (gray[y * width + x] == 0.toByte()) "██" else "  ")
                }
            }
            io.out(theme.renderSafe(Tone.PLAIN, row, secrets))
        }
        val facts = describe(code)
        say(io, theme, Tone.MUTED, "scan this code from another Flit device", secrets)
        say(io, theme, Tone.VALUE, "${facts.host}  fp ${facts.fingerprintPrefix}", secrets)
        return 0
    }

    /**
     * `qr scan [code]`. Reads a pasted code from the argument, the injected
     * hidden-input seam or one plain line. It presents safe facts only: no pin,
     * no target, no circle state and no network action.
     */
    fun scan(tokens: List<String>, io: ReplIo, theme: Theme): Int {
        val raw = codeText(tokens, io)?.takeIf { it.isNotBlank() }
            ?: return refuse(io, theme, NO_CODE)
        if (raw.length > MAX_CODE_CHARS) return refuse(io, theme, BAD_CODE)
        if (!isFlitAddAuthority(raw)) return refuse(io, theme, BAD_AUTHORITY)
        val code = parseAddCode(raw) ?: return refuse(io, theme, BAD_CODE)
        if (!code.lanOnly) return refuse(io, theme, OFF_LAN)

        val secrets = secretsOf(raw, code)
        val facts = describe(code)
        say(io, theme, Tone.LABEL, "pairing code", secrets)
        say(io, theme, Tone.VALUE, "host ${facts.host}", secrets)
        say(io, theme, Tone.VALUE, "fp ${facts.fingerprintPrefix}", secrets)
        if (facts.isInvite) say(io, theme, Tone.WARN, INVITE_BOUNDARY, secrets)
        return 0
    }

    /**
     * `qr add [code]`. Pinning is a PRIVILEGED action: the only consent path is
     * [ShellSocialGateGuard], which requires a TTY and one fresh affirmative
     * answer. A piped `yes` cannot authorize a pin. A scan never pins by itself,
     * an invite is not a device pairing, and a code without a canonical device
     * identity cannot become a trust anchor.
     */
    fun add(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        sink: (QrPin) -> Unit = {},
    ): Int {
        val raw = codeText(tokens, io)?.takeIf { it.isNotBlank() }
            ?: return refuse(io, theme, NO_CODE)
        if (raw.length > MAX_CODE_CHARS) return refuse(io, theme, BAD_CODE)
        if (!isFlitAddAuthority(raw)) return refuse(io, theme, BAD_AUTHORITY)
        val code = parseAddCode(raw) ?: return refuse(io, theme, BAD_CODE)
        if (!code.lanOnly) return refuse(io, theme, OFF_LAN)
        if (describe(code).isInvite) return refuse(io, theme, INVITE_BOUNDARY)

        val fp = code.fingerprint.trim().uppercase(Locale.ROOT)
        if (!validFp(fp)) return refuse(io, theme, NO_IDENTITY)

        val secrets = secretsOf(raw, code)
        val facts = describe(code)
        // PRIVILEGED gate: a TTY is mandatory, the answer is fresh, and a piped
        // yes or a --yes flag can never authorize a trust-anchor write. The
        // guard's fixed prompt is redacted with the same secrets as every other
        // sink in this file. Returning 2 means the sink and session stay untouched.
        if (ShellSocialGateGuard.consent("qr add", io, theme, secrets = secrets) != 0) return 2

        val pin = QrPin(
            fingerprint = fp,
            alias = facts.alias,
            host = code.ip.trim(),
            port = code.port,
        )
        val stored = runCatching { sink(pin) }.isSuccess
        if (!stored) return refuse(io, theme, STORE_FAILED)
        session.observe(
            SessionState(
                currentTarget = if (pin.port > 0) "${pin.host}:${pin.port}" else pin.host,
                currentPeerFp = fp,
            ),
        )
        say(io, theme, Tone.SUCCESS, "$PINNED (fp ${facts.fingerprintPrefix})", secrets)
        return 0
    }

    /** A session pin is a canonical 64-hex SHA-256 digest, nothing shorter or longer. */
    private fun validFp(fp: String): Boolean =
        fp.length == 64 && fp.all { c -> c in '0'..'9' || c in 'A'..'F' }

    /** Prefer an explicit token, then hidden input, then one plain line. */
    private fun codeText(tokens: List<String>, io: ReplIo): String? {
        val arg = tokens.getOrNull(1)?.takeIf { it.isNotBlank() }
        if (arg != null) return arg
        val hidden = io.readSecret?.invoke("code: ")
        if (hidden != null) {
            val text = String(hidden)
            hidden.fill('\u0000')
            return text
        }
        return io.readLine()
    }

    /** Register every value that must never reach a sink in clear text. */
    private fun secretsOf(raw: String, code: QrAdd): List<String> = buildList {
        add(raw.trim())
        add(code.uri())
        add(code.fingerprint)
        code.token?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
        code.invite?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
    }

    private fun say(
        io: ReplIo,
        theme: Theme,
        tone: Tone,
        text: String,
        secrets: Collection<String>,
    ) {
        io.out(theme.renderSafe(tone, text, secrets))
    }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.render(Tone.WARN, body))
        return 2
    }
}
