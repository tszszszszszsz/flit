package app.flit.share.harness.shell

/**
 * Pure help rendering for the interactive shell.
 *
 * Both entry points are seams: they read only the injected [CommandRegistry] and
 * [Theme], and write only through the injected `out` sink. They never read the
 * environment, never touch a terminal, and never introduce an ESC byte when
 * [Theme.colors] is false -- every styled span goes through [Theme.render],
 * whose plain mode is the identity.
 *
 * No version or tag claim, slogan, narration, attribution or secret value is
 * produced here. Unknown lookups are answered with a fixed neutral line and do
 * not echo the caller's token, so a token that happens to be a secret can never
 * leak through an error path.
 */
object ShellHelp {

    private const val INDEX_HEADING = "Commands"
    private const val UNKNOWN = "Unknown command."
    private const val ALIASES_LABEL = "Aliases: "

    /**
     * Emit one row per available canonical name and per alias of an available
     * spec. Each row carries the spec's group and help line. Unavailable specs
     * are skipped entirely. Rows are deterministic: canonical name first, then
     * aliases in sorted order.
     */
    fun index(registry: CommandRegistry, theme: Theme, out: (String) -> Unit) {
        val rows = ArrayList<Pair<String, CommandSpec>>()
        for (spec in registry.available()) {
            rows.add(spec.name to spec)
            for (alias in spec.aliases.sorted()) rows.add(alias to spec)
        }

        out(theme.render(Tone.HEADING, INDEX_HEADING))
        if (rows.isEmpty()) return

        val width = rows.maxOf { it.first.length }
        for ((name, spec) in rows) {
            val label = theme.render(Tone.LABEL, name.padEnd(width))
            val group = theme.render(Tone.MUTED, spec.group)
            val helpLine = theme.render(Tone.VALUE, spec.helpLine)
            out("  $label  $group  $helpLine")
        }
    }

    /**
     * Resolve [name] through the registry (canonical names and aliases both
     * resolve) and emit its detail. Returns true when a spec was found, false
     * otherwise. The unresolved token is never echoed back to [out].
     */
    fun topic(name: String, registry: CommandRegistry, theme: Theme, out: (String) -> Unit): Boolean {
        val spec = registry.resolve(name) ?: run {
            out(theme.render(Tone.WARN, UNKNOWN))
            return false
        }

        out(theme.render(Tone.HEADING, spec.name))
        if (spec.aliases.isNotEmpty()) {
            out(theme.render(Tone.MUTED, ALIASES_LABEL + spec.aliases.sorted().joinToString(", ")))
        }
        out(theme.render(Tone.LABEL, spec.group))
        out(theme.render(Tone.VALUE, spec.helpLine))
        // Detail is emitted verbatim: it is registry data, not styling input.
        // PLAIN rendering is the identity in both colour modes, so no ESC byte
        // is introduced here under any theme.
        out(theme.render(Tone.PLAIN, spec.detail))
        return true
    }
}
