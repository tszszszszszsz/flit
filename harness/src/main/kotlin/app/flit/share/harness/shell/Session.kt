package app.flit.share.harness.shell

import java.util.Locale

/**
 * One row of the last catalogue the user explicitly listed. The [id] is an opaque
 * token printed by `list`; it is never a row number, a path or a selector supplied
 * by a peer. Rows are stored in printed order so `get 1` picks `lastList[0]`.
 */
data class ListRow(val id: String, val name: String, val size: Long, val sha256: String)

/**
 * Non-secret shell context. Every field is a UI value: it may be remembered by
 * default, but it is only ever rendered through a safe form. A ticket URI, which
 * embeds a live token, is never accepted in any field -- [Session] drops it and
 * registers its value (and the token it carries) for the output redactor instead.
 *
 * [shortFpOnly] controls rendering only: by default [Session.redacted] shows a
 * 12-character fingerprint instead of the full 64-hex pin held in memory.
 */
data class SessionState(
    val currentTarget: String? = null,
    val currentPeerFp: String? = null,
    val currentCircleId: String? = null,
    val lastList: List<ListRow> = emptyList(),
    val dest: String? = null,
    val port: Int? = null,
    val shortFpOnly: Boolean = true,
)

/**
 * In-memory session context with a single mutation seam.
 *
 * All inputs are validated fail-closed: a rejected value is dropped, never
 * rewritten into a different command or a different value. [applyDefaults] emits
 * only fixed `--flag`, `value` pairs for the typed command, never a positional
 * token, never an action or consent flag, and never a registered secret.
 * [redacted] returns a copy safe to hand to a display or log sink, and [secrets]
 * hands the live secret values to the output redactor. No constructor or method
 * starts a job, dials a peer or touches the environment.
 */
class Session(initial: SessionState = SessionState()) {

    private val knownSecrets = LinkedHashSet<String>()

    /** Current context. Direct assignment is sanitised with the same rules. */
    var state: SessionState = sanitize(initial, collectSecrets = true)
        set(value) {
            field = sanitize(value, collectSecrets = true)
        }

    /**
     * Merge an observed patch into [state]: non-null fields win, an empty [lastList]
     * in a patch means "no new list observed" rather than a clear. [shortFpOnly] is
     * an explicit setting carried by the patch. Invalid or secret-bearing values
     * are dropped and returned state is always a fresh, sanitised instance.
     */
    fun observe(patch: SessionState): SessionState {
        val clean = sanitize(patch, collectSecrets = true)
        state = SessionState(
            currentTarget = clean.currentTarget ?: state.currentTarget,
            currentPeerFp = clean.currentPeerFp ?: state.currentPeerFp,
            currentCircleId = clean.currentCircleId ?: state.currentCircleId,
            lastList = if (clean.lastList.isEmpty()) state.lastList else clean.lastList,
            dest = clean.dest ?: state.dest,
            port = clean.port ?: state.port,
            shortFpOnly = clean.shortFpOnly,
        )
        return state
    }

    /**
     * Prepend remembered defaults for flags the user omitted. The command is read
     * from the first user token (with the settled aliases folded to their canonical
     * name); every other user token is passed through untouched. Only four flags
     * are ever injected: `--host-fp` for `list`/`get`, `--dest` for `get`, `--port`
     * for `host` and `--circle` for `circle`. A value already present as a flag is
     * skipped, and no default is ever a bare token, a bearer URI or a known secret.
     */
    fun applyDefaults(argv: List<String>): List<String> {
        if (argv.isEmpty()) return emptyList()

        val command = canonical(argv[0])
        val present = HashSet<String>()
        for (token in argv) {
            if (token.startsWith("--")) {
                val end = token.indexOf('=')
                present.add(if (end < 0) token else token.substring(0, end))
            }
        }

        val defaults = ArrayList<Pair<String, String>>(3)
        fun add(flag: String, value: String?) {
            if (value == null || present.contains(flag)) return
            if (value.isEmpty() || value.length > MAX_VALUE_LENGTH) return
            if (value.startsWith("-") || hasControl(value) || isCodeUri(value)) return
            if (knownSecrets.contains(value)) return
            defaults.add(flag to value)
        }

        when (command) {
            "list", "get" -> {
                add("--host-fp", state.currentPeerFp?.takeIf(::is64Hex))
                if (command == "get") add("--dest", state.dest?.takeIf(::safeDest))
            }
            "host" -> add("--port", state.port?.takeIf(::validPort)?.toString())
            "circle" -> add("--circle", state.currentCircleId?.takeIf(::validName))
        }

        if (defaults.isEmpty()) return argv.toList()
        val result = ArrayList<String>(argv.size + defaults.size * 2)
        for ((flag, value) in defaults) {
            result.add(flag)
            result.add(value)
        }
        result.addAll(argv)
        return result
    }

    /**
     * A copy whose fields are safe for display or logging. Hostile values are
     * dropped, rows are revalidated, and the fingerprint is shortened unless
     * [SessionState.shortFpOnly] is explicitly false. This is a pure read.
     */
    fun redacted(): SessionState {
        val clean = sanitize(state, collectSecrets = false)
        val fp = clean.currentPeerFp?.takeIf(::is64Hex)?.let {
            if (clean.shortFpOnly) it.take(SHORT_FP_LENGTH) else it
        }
        return clean.copy(currentPeerFp = fp)
    }

    /** Immutable snapshot of secret values the output redactor must mask. */
    fun secrets(): Set<String> = knownSecrets.toSet()

    /** Forget secret values only; remembered UI context is deliberately retained. */
    fun clearSecrets() {
        knownSecrets.clear()
    }

    private fun sanitize(s: SessionState, collectSecrets: Boolean): SessionState {
        return SessionState(
            currentTarget = safeField(s.currentTarget, collectSecrets, ::validTarget),
            currentPeerFp = safeField(s.currentPeerFp, collectSecrets, ::is64Hex),
            currentCircleId = safeField(s.currentCircleId, collectSecrets, ::validName),
            lastList = safeRows(s.lastList, collectSecrets),
            dest = safeField(s.dest, collectSecrets, ::safeDest),
            port = s.port?.takeIf(::validPort),
            shortFpOnly = s.shortFpOnly,
        )
    }

    /**
     * Validate one UI field with the same rule everywhere. A bearer URI is never
     * treated as a UI value: it is dropped and registered for redaction in every
     * field, whatever its length, so a ticket cannot survive in a fingerprint,
     * circle id, destination or row either.
     */
    private fun safeField(value: String?, collect: Boolean, valid: (String) -> Boolean): String? {
        if (value == null) return null
        if (isCodeUri(value)) {
            if (collect) registerSecret(value)
            return null
        }
        return value.takeIf(valid)
    }

    private fun safeRows(rows: List<ListRow>, collect: Boolean): List<ListRow> {
        val kept = ArrayList<ListRow>(minOf(rows.size, MAX_ROWS))
        for (row in rows) {
            if (kept.size == MAX_ROWS) break
            val id = safeField(row.id, collect, ::validId)
            val name = safeField(row.name, collect, ::safeName)
            val sha = safeField(row.sha256, collect, ::is64Hex)
            if (id == null || name == null || sha == null || row.size < 0) continue
            kept.add(row)
        }
        return kept
    }

    /** Register a bearer URI and the `t=` value it carries, without rendering it. */
    private fun registerSecret(value: String?) {
        if (value.isNullOrEmpty()) return
        knownSecrets.add(value)
        var from = 0
        while (from < value.length) {
            val at = value.indexOf("t=", from, ignoreCase = true)
            if (at < 0) break
            var end = at + 2
            while (end < value.length && value[end] != '&' && !value[end].isWhitespace() && !value[end].isISOControl()) {
                end++
            }
            if (end > at + 2) knownSecrets.add(value.substring(at + 2, end))
            from = if (end > at) end else at + 2
        }
    }

    private fun canonical(token: String): String {
        if (token.length > MAX_VALUE_LENGTH) return ""
        return when (val lower = token.lowercase(Locale.ROOT)) {
            "dl", "download", "fetch" -> "get"
            "ls", "dir" -> "list"
            "share" -> "host"
            else -> lower
        }
    }

    /** A ticket URI is rejected by shape alone, including when it is oversized. */
    private fun isCodeUri(value: String): Boolean =
        value.startsWith("flit://", ignoreCase = true)

    private fun validTarget(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_VALUE_LENGTH / 2 || hasControl(value)) return false
        if (validName(value)) return true

        val host: String
        val port: String
        if (value.count { it == ':' } == 1) {
            host = value.substringBefore(':')
            port = value.substringAfter(':')
            if (port.isEmpty() || port.length > 5 || !port.all { it in '0'..'9' }) return false
            val number = port.toIntOrNull() ?: return false
            if (number !in 1..65535) return false
        } else {
            host = value
        }
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } &&
                (part.toIntOrNull() ?: return false) <= 255
        }
    }

    private fun safeDest(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_VALUE_LENGTH &&
            !value.startsWith("-") && !hasControl(value)

    private fun validName(value: String): Boolean {
        if (value.isEmpty() || value.length > 64 || value[0] == '-') return false
        return value.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-'
        }
    }

    /** Printed file names keep their spacing but never carry control bytes. */
    private fun safeName(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_NAME_LENGTH && !hasControl(value)

    private fun validId(value: String): Boolean =
        value.isNotEmpty() && value.length <= 128 && value[0] != '-' &&
            value.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-'
            }

    private fun is64Hex(value: String): Boolean =
        value.length == 64 && value.all { isHex(it) }

    private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun validPort(port: Int): Boolean = port in 1..65535

    private fun hasControl(value: String): Boolean = value.any { it.isISOControl() }

    private companion object {
        const val SHORT_FP_LENGTH = 12
        const val MAX_ROWS = 256
        const val MAX_NAME_LENGTH = 256
        const val MAX_VALUE_LENGTH = 4096
    }
}
