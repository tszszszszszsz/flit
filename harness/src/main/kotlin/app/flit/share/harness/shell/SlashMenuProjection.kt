package app.flit.share.harness.shell

import java.util.Locale

/** Default row budget for one slash-menu projection. */
const val DEFAULT_SLASH_MENU_LIMIT = 50

/** Hard ceiling on rows emitted by one slash-menu projection. */
const val MAX_SLASH_MENU_ROWS = 100

/**
 * One slash-menu entry. `detail` is deliberately not a field: the topic
 * explanation stays out of the registered surface. [aliases] holds the first-token
 * alternatives that do not collide with a canonical name, and [available] marks
 * a recorded boundary separately from an executable route.
 */
data class SlashMenuRow(
    val name: String,
    val group: String,
    val helpLine: String,
    val aliases: List<String>,
    val available: Boolean,
)

/**
 * Pure projection of registered [specs] into bounded slash-menu rows.
 *
 * The pipeline is fixed: canonical names are deduped case-folded with the first
 * spec winning; aliases that fold to a canonical name are dropped; rows are
 * sorted by group then name; the row count is capped at [limit] clamped to
 * [MAX_SLASH_MENU_ROWS]; surviving rows are filtered case-insensitively over
 * name, group, help line and aliases; finally each text field passes through
 * [ShellRedact.scrub] with no registered secrets, removing control bytes and
 * shortening a 64-hex run. [query] is a match predicate only and is never
 * copied into a row. No session, sink, terminal or environment is read here.
 */
fun slashMenuRows(
    specs: List<CommandSpec>,
    query: String = "",
    limit: Int = DEFAULT_SLASH_MENU_LIMIT,
): List<SlashMenuRow> {
    fun fold(value: String): String = value.lowercase(Locale.ROOT)

    val seen = HashSet<String>()
    val kept = ArrayList<CommandSpec>()
    for (spec in specs) {
        if (seen.add(fold(spec.name))) kept.add(spec)
    }
    val canonical = seen.toSet()

    val projected = kept.map { spec ->
        SlashMenuRow(
            name = spec.name,
            group = spec.group,
            helpLine = spec.helpLine,
            aliases = spec.aliases.filterNot { fold(it) in canonical }.toList(),
            available = spec.available,
        )
    }

    val sorted = projected.sortedWith(compareBy<SlashMenuRow> { it.group }.thenBy { it.name })
    val capped = sorted.take(limit.coerceIn(0, MAX_SLASH_MENU_ROWS))

    val needle = fold(query)
    val filtered = if (needle.isEmpty()) capped else capped.filter { row ->
        fold(row.name).contains(needle) ||
            fold(row.group).contains(needle) ||
            fold(row.helpLine).contains(needle) ||
            row.aliases.any { fold(it).contains(needle) }
    }

    return filtered.map { row ->
        row.copy(
            name = ShellRedact.scrub(row.name, emptyList()),
            group = ShellRedact.scrub(row.group, emptyList()),
            helpLine = ShellRedact.scrub(row.helpLine, emptyList()),
            aliases = row.aliases.map { ShellRedact.scrub(it, emptyList()) },
        )
    }
}
