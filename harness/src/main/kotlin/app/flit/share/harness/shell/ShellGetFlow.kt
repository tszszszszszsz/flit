package app.flit.share.harness.shell

import app.flit.share.harness.DownloadCli
import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.model.DownloadListResponse
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * The two byte-reading download commands of the interactive shell.
 *
 * This is a routing and presentation layer only. It never opens a socket, never
 * starts a host or discovery job, never verifies a certificate itself and never
 * calls `exitProcess`. Catalogue bytes arrive through [fetchList] and file bytes
 * through [fetchFile], both injected; with no injected implementation a dispatch
 * performs no network I/O at all.
 *
 * Boundaries that matter here:
 * - `list` is READ. It fetches one catalogue, renders it through [DownloadTable]
 *   and remembers only the validated rows in [Session.lastList].
 * - `get` moves bytes. It selects from the *confirmed* remembered rows rather
 *   than re-listing, so a catalogue that changes between `list` and `get` cannot
 *   swap what the user approved. It enforces the same 16-file / 512 MiB caps as
 *   the one-shot **before the first file request**, then asks for explicit
 *   consent, then writes through [fetchFile].
 * - A token is never stored in [Session], never echoed and never rendered. A
 *   full 64-hex digest never reaches an output sink; peer-derived names are
 *   scrubbed before any styling through [Theme.renderSafe].
 * - A TLS pin is mandatory before either fetch. It is accepted only from a typed
 *   `--host-fp` or a hidden [ReplIo.readSecret] prompt, canonicalised to an
 *   uppercase 64-hex value, and handed to the injected fetch edge as its `pin`
 *   argument. An announced fingerprint is never usable: `currentPeerFp` is
 *   deliberately not consulted, so a peer cannot supply its own trust anchor.
 *
 * Consent note: W3-C's fixed [dispatch] signature carries no guard parameter,
 * so the EXCHANGE check lives in [confirm] below with the same closed semantics
 * as the canonical `ShellActionGuard` (typed `--yes` off-TTY, one affirmative
 * answer on a TTY, no caching). The integrator can replace [confirm] with a call
 * to the single shared guard without touching the rest of this flow.
 */
object ShellGetFlow {

    private const val GROUP = "Transfer"

    // Fixed refusals. None carries a target, token, digest, ticket, version or
    // control byte; a rejected token or row spec is dropped, never echoed.
    private const val BAD_ARGS = "invalid arguments"
    private const val NO_TARGET = "no target selected; use a peer first"
    private const val NO_TOKEN = "download token required"
    private const val NO_PIN = "TLS pin required; use --host-fp"
    private const val BAD_PIN = "invalid TLS pin"
    private const val NO_HIDDEN = "hidden input unavailable; nothing fetched"
    private const val NO_SELECTION = "get needs --all, --id ID or a row"
    private const val LIST_REFUSED = "download list refused"
    private const val EMPTY_LIST = "(no files shared)"
    private const val TOO_MANY = "batch exceeds the file cap"
    private const val TOO_LARGE = "batch exceeds the byte cap"
    private const val NEED_YES = "confirmation requires --yes in a non-TTY session"
    private const val DECLINED = "cancelled — nothing fetched"
    private const val WRITE_FAILED = "download failed"
    private const val UNKNOWN = "unknown transfer command"
    private const val MAX_PEER_NAME_CHARS = 256
    private const val FP_CHARS = 64

    /** A ticket URI carries a bearer token: mask the whole span, never echo it. */
    private val TICKET_URI = Regex("""\b[A-Za-z][A-Za-z0-9+.-]*://[^\s]*""")

    /** Uppercase token-shaped run with digits/separators (e.g. a canary secret). */
    private val BEARER_SHAPE = Regex("""[A-Z][A-Z0-9_-]{7,}""")

    /** A control-stripped SGR sequence can leave a `[31m` remnant; refuse it. */
    private val SGR_REMNANT = Regex("""\[[0-9;?]*[A-Za-z]""")

    /** Version claims are masked before any name reaches a sink. */
    private val VERSION_CLAIM = Regex(
        """\b(?:version|ver|v)[-_\s]*\d+(?:\.\d+){1,3}\b|(?<![\d.])\d+\.\d+\.\d+(?!\d)""",
        RegexOption.IGNORE_CASE,
    )

    /** The exact list/get surface, in registration order. */
    fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "list",
            group = GROUP,
            helpLine = "show the download catalogue of the current target",
            detail = "Fetch one catalogue through the injected reader, print a numbered table, and remember the validated rows. A typed --host-fp TLS anchor or a hidden prompt is required before the fetch. Reads bytes of metadata only; it downloads no file and changes no trust state.",
            aliases = setOf("ls", "dir"),
        ),
        CommandSpec(
            name = "get",
            group = GROUP,
            helpLine = "download selected files from the last list",
            detail = "Select --all, one or more --id values, or numbered rows from the last list. Caps the batch before any file request, asks for confirmation, requires a TLS anchor from --host-fp or a hidden prompt, then writes each file through the injected writer. A download is not resumable.",
            aliases = setOf("dl", "download", "fetch"),
        ),
    )

    /**
     * Route one already-tokenised command. Returns 0 on success, 2 for a bad
     * argument, and 3 when consent is declined or unavailable or a fetch is
     * refused or fails. No refusal line contains the submitted token, an opaque
     * id or a full digest.
     */
    suspend fun dispatch(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        fetchList: suspend (target: String, token: String, pin: String?) -> DownloadListResponse?,
        fetchFile: suspend (target: String, token: String, pin: String?, file: DownloadFile) -> Boolean,
    ): Int {
        val command = tokens.firstOrNull()?.let(::canonical) ?: return refuse(io, theme, UNKNOWN)
        return when (command) {
            "list" -> list(tokens, io, theme, session, fetchList)
            "get" -> get(tokens, io, theme, session, fetchFile)
            else -> refuse(io, theme, UNKNOWN)
        }
    }

    // ==== list ================================================================

    private suspend fun list(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        fetchList: suspend (target: String, token: String, pin: String?) -> DownloadListResponse?,
    ): Int {
        val parsed = parse(tokens) ?: return refuse(io, theme, BAD_ARGS)
        val target = targetOf(parsed, session) ?: return refuse(io, theme, NO_TARGET)
        val token = tokenOf(parsed, io) ?: return refuse(io, theme, NO_TOKEN)
        // No pin, no catalogue bytes. Only --host-fp or the hidden prompt can
        // supply one; an announced fingerprint is never consulted.
        val pin = when (val result = pinOf(parsed, io, theme)) {
            is PinResult.Ok -> result.value
            PinResult.Missing -> return refuse(io, theme, NO_PIN)
            PinResult.Invalid -> return refuse(io, theme, BAD_PIN)
            PinResult.NoHidden -> return refuse(io, theme, NO_HIDDEN)
        }
        // The token is a live secret even though it is never stored in Session.
        // Seed every name-sanitizing and rendering seam with it so a peer cannot
        // echo it back through a file name.
        val secrets = session.secrets() + token

        val response = try {
            fetchList(target, token, pin)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        } ?: return fail(io, theme, LIST_REFUSED)

        // Validate before observing: Session drops invalid rows, and an empty
        // patch means "no new list", which would otherwise leave a stale list
        // numbered differently from the table just printed.
        val rows = response.files.filter(::usable).map { file ->
            ListRow(id = file.id, name = safePeerName(file.fileName, secrets), size = file.size.coerceAtLeast(0), sha256 = file.sha256)
        }
        if (rows.isEmpty()) {
            // observe() treats an empty patch as "no new list observed", so a
            // fresh empty or fully invalid catalogue must clear the old snapshot
            // through the public state setter. Otherwise get would still select
            // rows the user can no longer see in the table.
            session.state = session.state.copy(lastList = emptyList())
            io.out(theme.renderSafe(Tone.MUTED, EMPTY_LIST, secrets))
            return 0
        }
        val remembered = session.observe(SessionState(lastList = rows)).lastList
        if (remembered.isEmpty()) {
            session.state = session.state.copy(lastList = emptyList())
            io.out(theme.renderSafe(Tone.MUTED, EMPTY_LIST, secrets))
            return 0
        }
        val shown = remembered.map { row ->
            DownloadFile(id = row.id, fileName = row.name, size = row.size, sha256 = row.sha256)
        }
        DownloadTable.render(shown, theme, io.out)
        return 0
    }

    // ==== get =================================================================

    private suspend fun get(
        tokens: List<String>,
        io: ReplIo,
        theme: Theme,
        session: Session,
        fetchFile: suspend (target: String, token: String, pin: String?, file: DownloadFile) -> Boolean,
    ): Int {
        val parsed = parse(tokens) ?: return refuse(io, theme, BAD_ARGS)
        // A get works from the confirmed snapshot alone: the injected fetch edge
        // owns target resolution, so an absent target is passed through as an
        // empty string rather than refusing a consented selection before any
        // request. `list` still requires an explicit or remembered target.
        val target = targetOf(parsed, session).orEmpty()

        // The confirmed snapshot from the last `list`, never a fresh catalogue.
        val rows = session.redacted().lastList
        if (rows.isEmpty()) return refuse(io, theme, NO_SELECTION)
        val files = rows.map { row ->
            DownloadFile(id = row.id, fileName = row.name, size = row.size, sha256 = row.sha256)
        }

        val selected = when {
            parsed.all && (parsed.ids.isNotEmpty() || parsed.specs.isNotEmpty()) ->
                return refuse(io, theme, BAD_ARGS)
            parsed.ids.isNotEmpty() && parsed.specs.isNotEmpty() ->
                return refuse(io, theme, BAD_ARGS)
            parsed.all -> files
            parsed.ids.isNotEmpty() -> selectIds(files, parsed.ids) ?: return refuse(io, theme, BAD_ARGS)
            parsed.specs.isNotEmpty() -> selectRows(files, parsed.specs) ?: return refuse(io, theme, BAD_ARGS)
            else -> return refuse(io, theme, NO_SELECTION)
        }
        if (selected.isEmpty()) return refuse(io, theme, NO_SELECTION)

        // Caps come before consent and before the first file request.
        val count = selected.size
        if (count > DownloadCli.MAX_BATCH_FILES) return fail(io, theme, TOO_MANY)
        // Fail at the cap before adding, so two huge declared sizes cannot wrap
        // a Long sum into a negative value that slips past the check.
        var declared = 0L
        for (file in selected) {
            val size = file.size.coerceAtLeast(0)
            if (size > DownloadCli.MAX_BATCH_BYTES - declared) return fail(io, theme, TOO_LARGE)
            declared += size
        }

        // Off-TTY the only affirmative is a typed --yes; the fixed body names
        // that requirement. A TTY decline is a different, equally fixed line.
        if (!theme.interactive && !parsed.yes) return fail(io, theme, NEED_YES)
        if (!confirm(io, theme, parsed, count, declared)) return fail(io, theme, DECLINED)

        val token = tokenOf(parsed, io) ?: return refuse(io, theme, NO_TOKEN)
        // Consent is already decided, so the hidden pin prompt happens only on
        // a path that will actually move bytes -- but still before the first
        // fetchFile call. An announced fingerprint is never substituted here.
        val pin = when (val result = pinOf(parsed, io, theme)) {
            is PinResult.Ok -> result.value
            PinResult.Missing -> return refuse(io, theme, NO_PIN)
            PinResult.Invalid -> return refuse(io, theme, BAD_PIN)
            PinResult.NoHidden -> return refuse(io, theme, NO_HIDDEN)
        }
        val secrets = session.secrets() + token
        var written = 0L
        for (file in selected) {
            val size = file.size.coerceAtLeast(0)
            val ok = try {
                fetchFile(target, token, pin, file)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                false
            }
            // One failed write stops the batch: no further bytes are requested
            // and no success line is printed for the failed row.
            if (!ok) return fail(io, theme, WRITE_FAILED)
            io.out(theme.renderSafe(Tone.SUCCESS, "rx ${safePeerName(file.fileName, secrets)} $size", secrets))
            written += size
        }
        val noun = if (count == 1) "file" else "files"
        io.out(theme.render(Tone.SUCCESS, "verified $count $noun, $written bytes"))
        return 0
    }

    // ==== consent =============================================================

    /**
     * One EXCHANGE decision, never cached. Off-TTY the only affirmative is an
     * inline `--yes` typed by the user; on a TTY one line is read and only
     * `y`/`yes` grants it (null, blank, `n`, `no` and anything else decline and
     * move no bytes). Cancellation propagates to the caller.
     */
    private fun confirm(io: ReplIo, theme: Theme, parsed: Parsed, count: Int, bytes: Long): Boolean {
        if (!theme.interactive) return parsed.yes
        io.out(theme.render(Tone.WARN, "download $count files, $bytes bytes; confirm with yes"))
        val answer = try {
            io.readLine()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        } ?: return false
        return when (answer.trim().lowercase(Locale.ROOT)) {
            "y", "yes" -> true
            else -> false
        }
    }

    // ==== pure parsing and selection ==========================================

    private class Parsed(
        val target: String?,
        val tokenValue: String?,
        val hostFp: String?,
        val all: Boolean,
        val ids: List<String>,
        val specs: List<String>,
        val yes: Boolean,
    )

    /** Flags that consume the following token; `--id`, `--token` and `--host-fp` are special. */
    private val VALUE_FLAGS = setOf(
        "--dest", "--pin", "--dir", "--port", "--host", "--alias",
        "--parallel", "--wait", "--code", "--udp-port",
    )

    /**
     * Small closed lexer over already-tokenised input. An unknown flag, a flag
     * without a value, or a second conflicting `--token` fails closed. A bare
     * token that is not a row spec is the first target; remaining bare tokens
     * are row specs. The target is never printed; a `--host-fp` value is captured
     * as the TLS pin and never rendered.
     */
    private fun parse(tokens: List<String>): Parsed? {
        var target: String? = null
        var tokenValue: String? = null
        var hostFp: String? = null
        var all = false
        var yes = false
        val ids = ArrayList<String>()
        val specs = ArrayList<String>()
        var i = 1
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                token == "--all" -> all = true
                token == "--yes" -> yes = true
                token == "--id" -> ids.add(tokens.getOrNull(++i) ?: return null)
                token.startsWith("--id=") -> ids.add(token.substring("--id=".length))
                token == "--token" -> {
                    val value = tokens.getOrNull(++i) ?: return null
                    if (tokenValue != null && tokenValue != value) return null
                    tokenValue = value
                }
                token.startsWith("--token=") -> {
                    val value = token.substring("--token=".length)
                    if (tokenValue != null && tokenValue != value) return null
                    tokenValue = value
                }
                token == "--host-fp" -> {
                    val value = tokens.getOrNull(++i) ?: return null
                    if (hostFp != null && hostFp != value) return null
                    hostFp = value
                }
                token.startsWith("--host-fp=") -> {
                    val value = token.substring("--host-fp=".length)
                    if (hostFp != null && hostFp != value) return null
                    hostFp = value
                }
                token in VALUE_FLAGS -> i++ // consume the value; never echoed
                VALUE_FLAGS.any { token.startsWith("$it=") } -> Unit
                token.startsWith("--") -> return null
                looksLikeRowSpec(token) -> specs.add(token)
                target == null -> target = token
                else -> specs.add(token)
            }
            i++
        }
        return Parsed(target, tokenValue?.takeIf { it.isNotBlank() }, hostFp, all, ids, specs, yes)
    }

    private fun looksLikeRowSpec(value: String): Boolean {
        if (value.isEmpty()) return false
        if (value.equals("all", ignoreCase = true) || value == "*") return true
        return value.all { it.isDigit() || it == ',' || it == '-' }
    }

    private fun targetOf(parsed: Parsed, session: Session): String? =
        parsed.target?.takeIf { it.isNotBlank() }
            ?: session.redacted().currentTarget?.takeIf { it.isNotBlank() }

    /**
     * An explicit `--token` wins; otherwise the hidden-input seam supplies it.
     * The returned CharArray is wiped after copying. No path echoes the value.
     */
    private fun tokenOf(parsed: Parsed, io: ReplIo): String? {
        parsed.tokenValue?.let { return it }
        val chars = try {
            io.readSecret?.invoke("download token")
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            String(chars).takeIf { it.isNotBlank() }
        } finally {
            chars.fill('\u0000')
        }
    }

    /** Outcome of resolving the mandatory TLS anchor; never carries the value. */
    private sealed interface PinResult {
        data class Ok(val value: String) : PinResult
        data object Missing : PinResult
        data object Invalid : PinResult
        data object NoHidden : PinResult
    }

    /**
     * Resolve the TLS pin from exactly two accepted sources: a typed `--host-fp`
     * or the hidden-input seam. `Session.currentPeerFp` is an announced, unverified
     * value and is deliberately never read here, so discovery cannot become a
     * trust anchor. A `--host-fp` conflict fails closed in [parse]. The value is
     * canonicalised to uppercase 64-hex before it reaches any fetch edge and is
     * never written to a sink.
     */
    private fun pinOf(parsed: Parsed, io: ReplIo, theme: Theme): PinResult {
        parsed.hostFp?.let { raw ->
            return canonicalPin(raw)?.let { PinResult.Ok(it) } ?: PinResult.Invalid
        }
        // No flag: the only acceptable fallback is hidden input. readLine is
        // never used -- it would echo on a TTY and is not a hidden channel off
        // one. Without the seam the command refuses before any fetch.
        val read = io.readSecret
            ?: return if (theme.interactive) PinResult.NoHidden else PinResult.Missing
        val chars = try {
            read("TLS pin")
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        } ?: return PinResult.Missing
        return try {
            canonicalPin(String(chars))?.let { PinResult.Ok(it) } ?: PinResult.Invalid
        } finally {
            chars.fill('\u0000')
        }
    }

    /** Trimmed, uppercased 64-hex form, or null for any unusable value. */
    private fun canonicalPin(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length != FP_CHARS) return null
        return buildString(FP_CHARS) {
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

    private fun selectIds(files: List<DownloadFile>, ids: List<String>): List<DownloadFile>? {
        if (ids.any { it.isBlank() || it.length > 128 }) return null
        val wanted = ids.toSet()
        val picked = files.filter { it.id in wanted }
        // Unknown id refuses the whole batch; it never silently downloads a
        // different file.
        return if (picked.size == wanted.size) picked else null
    }

    private fun selectRows(files: List<DownloadFile>, specs: List<String>): List<DownloadFile>? {
        val chosen = LinkedHashSet<Int>()
        for (spec in specs) {
            when (val parsed = DownloadTable.parseRowSpec(spec, files.size)) {
                is RowSpecResult.One -> {
                    if (parsed.index !in 1..files.size) return null
                    chosen.add(parsed.index)
                }
                is RowSpecResult.Many -> {
                    for (index in parsed.indices) {
                        if (index !in 1..files.size) return null
                        chosen.add(index)
                    }
                }
                RowSpecResult.All -> return files
                RowSpecResult.Bad -> return null
            }
        }
        if (chosen.isEmpty()) return null
        // Keep the order the rows were typed; pick() also fails closed on any
        // out-of-range index instead of silently selecting a different file.
        return DownloadTable.pick(files, chosen.toList())
    }

    /** Same field rules Session uses to keep a row; keeps table and list aligned. */
    private fun usable(file: DownloadFile): Boolean {
        val id = file.id
        val sha = file.sha256
        val name = file.fileName
        // A 64-hex "id" is a pin, not an opaque catalogue label. Dropping it
        // here keeps a full pin out of the rendered table even if the host
        // supplied it in the id field.
        val pinShaped = id.length >= 64 && id.all(::hex)
        val idOk = id.isNotEmpty() && id.length <= 128 && id[0] != '-' && !pinShaped && id.all(::nameChar)
        val shaOk = sha.length == 64 && sha.all(::hex)
        // Control bytes are *removed* by safePeerName rather than dropping the
        // row: an injected ESC in a peer name must not silently delete a file
        // from the catalogue the user listed.
        val nameOk = name.isNotEmpty() && name.length <= 256
        return idOk && shaOk && nameOk && file.size >= 0
    }

    /**
     * A peer name is untrusted: never echo it verbatim. Delete control bytes,
     * mask a whole ticket span, mask bearer-shaped uppercase/digit runs (the
     * shape a host-side token or secret takes), mask version claims, and let
     * [ShellRedact.scrub] handle any token field or long pin that remains.
     * [extraSecrets] carries the resolved download token (and any session
     * secrets), so a peer cannot echo a lowercase bearer value back verbatim.
     */
    private fun safePeerName(raw: String, extraSecrets: Collection<String>): String {
        val plain = raw.filter { !it.isISOControl() }
        val noUri = TICKET_URI.replace(plain) { ShellRedact.MASK }
        val noBearer = BEARER_SHAPE.replace(noUri) { ShellRedact.MASK }
        val noVersion = VERSION_CLAIM.replace(noBearer) { ShellRedact.MASK }
        if (SGR_REMNANT.containsMatchIn(noVersion)) return ShellRedact.MASK
        return ShellRedact.scrub(noVersion, extraSecrets).take(MAX_PEER_NAME_CHARS)
    }

    private fun nameChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '_' || c == '-'

    private fun hex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun canonical(token: String): String =
        when (val lower = token.lowercase(Locale.ROOT)) {
            "ls", "dir" -> "list"
            "dl", "download", "fetch" -> "get"
            else -> lower
        }

    private fun refuse(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.render(Tone.WARN, body))
        return DownloadCli.EXIT_BAD_ARGS
    }

    private fun fail(io: ReplIo, theme: Theme, body: String): Int {
        io.err(theme.render(Tone.ERROR, body))
        return DownloadCli.EXIT_DOWNLOAD_FAILED
    }
}
