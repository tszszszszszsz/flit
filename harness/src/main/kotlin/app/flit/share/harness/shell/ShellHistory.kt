package app.flit.share.harness.shell

import java.util.Locale

/**
 * PURE history seam for the shell: a bounded list of command names only.
 *
 * A name is the first token of a line, folded with [Locale.ROOT]. Arguments,
 * secrets, full lines, terminal state, clock and environment are never read or
 * produced. Both operations are deterministic and terminal, and neither mutates
 * its input.
 */
object ShellHistory {

    /** Maximum number of remembered names; a full history drops its oldest entry. */
    const val CAPACITY: Int = 50

    /**
     * Canonical name of the first token of [line], or null when there is no name.
     * Blank, comment, over-long and otherwise rejected lines tokenize to nothing,
     * so they have no name. Only the first token is consulted; arguments are not.
     */
    fun nameOf(line: String): String? =
        ShellLine.tokenize(line).firstOrNull()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    /**
     * [entries] with [name] appended last, trimmed to the newest [CAPACITY].
     * When already full, the oldest entry is dropped. Input is never mutated.
     */
    fun append(entries: List<String>, name: String): List<String> =
        (entries + name).takeLast(CAPACITY)
}
