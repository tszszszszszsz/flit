package app.flit.share.harness.shell

import app.flit.share.harness.DownloadCli
import app.flit.share.protocol.model.DownloadFile
import java.util.Locale

/**
 * Result of one typed row selection. [One] and [Many] carry 1-based row numbers
 * into the list last printed by [DownloadTable.render]; [All] is the explicit
 * select-everything form and [Bad] is the single fixed refusal. No variant carries
 * user text, so a refusal can never echo a selector, token or peer-supplied value.
 */
sealed interface RowSpecResult {
    data class One(val index: Int) : RowSpecResult
    data class Many(val indices: List<Int>) : RowSpecResult
    data object All : RowSpecResult
    data object Bad : RowSpecResult
}

/**
 * Pure numbered view of a decoded download catalogue plus the two pure selection
 * seams used by `get`. Nothing here reads the environment, the clock or a socket,
 * starts a job, or changes session state: every line is written through the
 * injected [render] sink, and every selection is computed from injected values.
 *
 * Sanitization is fail-closed and happens before any [Theme.render] call:
 *  - the opaque id is printed only when it matches the closed safe-token shape;
 *    an over-long value (including a 64-hex pin) becomes a fixed placeholder;
 *  - the digest is always shortened to [SHA_CHARS] characters, in colour mode as
 *    well as PLAIN, so no full pin can reach any sink;
 *  - the name reuses [DownloadCli.displayName], the one-shot command's existing
 *    sanitizer, then masks version-claim shapes without changing cell width;
 *  - header/summary tones are the only styled spans; peer-supplied cells are
 *    rendered with [Tone.PLAIN] and never carry an SGR sequence of their own;
 *  - all fixed strings are free of token, URI, version, tag and ESC content.
 */
object DownloadTable {

    private const val NUM_CHARS = 2
    private const val ID_CHARS = 32
    private const val SHA_CHARS = 12
    private const val NAME_CHARS = 24
    private const val SIZE_CHARS = 9
    private const val MAX_SPEC_CHARS = 64
    private const val MAX_EXPAND = 256

    /** The catalogue's stable id is an opaque token, not a path or a row number. */
    private val SAFE_ID = Regex("[A-Za-z0-9._-]{1,$ID_CHARS}")
    private val DECIMAL = Regex("[0-9]+")

    /**
     * A version claim smuggled into a peer name. The lookarounds keep an ordinary
     * dotted quad such as 192.168.1.7 from being mistaken for a version.
     */
    private val VERSION_CLAIM = Regex(
        """\b(?:version|ver|v)[-_\s]*\d+(?:\.\d+){1,3}\b|(?<![\d.])\d+\.\d+\.\d+(?!\d)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Print one numbered line per supplied file, in supplied order. The row
     * number is the selector: row N maps to `files[N - 1]`. The list response is
     * already bounded upstream by the host catalogue, so no local silent cut is
     * applied here; callers that need an omitted count own that fixed line.
     */
    fun render(files: List<DownloadFile>, theme: Theme, out: (String) -> Unit) {
        if (files.isEmpty()) {
            out(theme.render(Tone.MUTED, "(no files shared)"))
            return
        }
        out(theme.render(Tone.MUTED, " " + header()))
        files.forEachIndexed { index, file ->
            val number = theme.render(Tone.LABEL, (index + 1).toString().padStart(NUM_CHARS))
            val id = theme.render(Tone.PLAIN, cellId(file.id))
            val size = theme.render(Tone.PLAIN, formatBytes(file.size).padStart(SIZE_CHARS))
            val sha = theme.render(Tone.PLAIN, cellSha(file.sha256))
            val name = theme.render(Tone.PLAIN, cellName(file.fileName))
            out(listOf(" $number", id, size, sha, name).joinToString(" ").trimEnd())
        }
    }

    /**
     * Parse one selection answer. Accepts a single number, comma-separated
     * numbers and inclusive ranges, or the single word `all`. Duplicates are
     * dropped in first-occurrence order. Every rejection returns the same
     * [RowSpecResult.Bad], regardless of which rule fired.
     */
    fun parseRowSpec(spec: String, count: Int): RowSpecResult {
        if (count <= 0) return RowSpecResult.Bad
        val raw = spec.trim()
        if (raw.isEmpty() || raw.length > MAX_SPEC_CHARS) return RowSpecResult.Bad
        if (raw.equals("all", ignoreCase = true)) return RowSpecResult.All

        val chosen = ArrayList<Int>()
        for (part in raw.split(',')) {
            val token = part.trim()
            if (token.isEmpty() || token.length > MAX_SPEC_CHARS) return RowSpecResult.Bad
            if ('-' in token) {
                val ends = token.split('-')
                if (ends.size != 2) return RowSpecResult.Bad
                val first = decimal(ends[0]) ?: return RowSpecResult.Bad
                val last = decimal(ends[1]) ?: return RowSpecResult.Bad
                if (first < 1 || first > last || last > count) return RowSpecResult.Bad
                if (last - first + 1 > MAX_EXPAND) return RowSpecResult.Bad
                for (row in first..last) if (row !in chosen) chosen.add(row)
            } else {
                val row = decimal(token) ?: return RowSpecResult.Bad
                if (row < 1 || row > count) return RowSpecResult.Bad
                if (row !in chosen) chosen.add(row)
            }
        }
        return when (chosen.size) {
            0 -> RowSpecResult.Bad
            1 -> RowSpecResult.One(chosen[0])
            else -> RowSpecResult.Many(chosen.toList())
        }
    }

    /**
     * Map 1-based row numbers back to the exact catalogue files, in the order
     * typed. Any out-of-range row is a refusal: an empty result lets the caller
     * fail closed before a single request is sent. Duplicates collapse without
     * reordering the remaining picks.
     */
    fun pick(files: List<DownloadFile>, rows: List<Int>): List<DownloadFile> {
        if (rows.isEmpty() || files.isEmpty()) return emptyList()
        if (rows.any { it < 1 || it > files.size }) return emptyList()
        return rows.distinct().map { files[it - 1] }
    }

    private fun header(): String = listOf(
        "#".padStart(NUM_CHARS),
        "ID".padEnd(ID_CHARS),
        "SIZE".padEnd(SIZE_CHARS),
        "SHA256".padEnd(SHA_CHARS),
        "NAME",
    ).joinToString(" ").trimEnd()

    /** Opaque id: verbatim when it is a bounded safe token, fixed `?` otherwise. */
    private fun cellId(raw: String): String {
        val clean = raw.filter { !it.isISOControl() }.trim()
        return if (clean.matches(SAFE_ID)) clean.padEnd(ID_CHARS) else "?".repeat(ID_CHARS)
    }

    /** Always a prefix: a full 64-hex digest is a pin and is never printed. */
    private fun cellSha(raw: String): String {
        val clean = raw.filter { !it.isISOControl() }.trim()
        val valid = clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return if (valid) clean.take(SHA_CHARS).lowercase(Locale.ROOT) else "?".repeat(SHA_CHARS)
    }

    /** Reuse the one-shot sanitizer, then mask version claims without shifting. */
    private fun cellName(raw: String): String {
        val bounded = raw.filter { !it.isISOControl() }.take(256)
        val withoutVersion = VERSION_CLAIM.replace(bounded) { match -> "?".repeat(match.value.length) }
        val safe = DownloadCli.displayName(withoutVersion)
        return if (raw.length > NAME_CHARS) {
            safe.take(NAME_CHARS - 1) + "~"
        } else {
            safe.take(NAME_CHARS)
        }
    }

    private fun decimal(token: String): Int? =
        token.takeIf { it.matches(DECIMAL) }?.toIntOrNull()

    /** Stable decimal formatting with a fixed rounding separator. */
    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        if (bytes < 1_024L) return "$bytes B"
        val units = listOf("KiB", "MiB", "GiB")
        var value = bytes / 1_024.0
        var unit = 0
        while (value >= 1_024.0 && unit < units.lastIndex) {
            value /= 1_024.0
            unit++
        }
        return "${String.format(Locale.ROOT, "%.1f", value)} ${units[unit]}"
    }
}
