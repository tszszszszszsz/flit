package app.flit.share.harness.shell

import java.util.Locale

/**
 * One shell command. [name] is canonical; [aliases] are first-token alternatives.
 * [helpLine] is the short index description, [detail] the topic explanation. A spec
 * with [available] = false is a recorded boundary: it is registered and explainable,
 * but it is not an executable route.
 */
data class CommandSpec(
    val name: String,
    val group: String,
    val helpLine: String,
    val detail: String,
    val aliases: Set<String> = emptySet(),
    val available: Boolean = true,
)

/**
 * Immutable view over a set of [CommandSpec]s. Names and aliases are indexed
 * case-insensitively, so a canonical name is preferred over any alias collision.
 * No secret, version or terminal escape byte is produced here.
 */
class CommandRegistry(specs: List<CommandSpec>) {

    private val allSpecs: List<CommandSpec> = specs.toList()

    private val byToken: Map<String, CommandSpec> = buildMap {
        // Aliases first: every canonical name then overrides a colliding alias.
        for (spec in allSpecs) {
            for (alias in spec.aliases) {
                putIfAbsent(fold(alias), spec)
            }
        }
        val claimed = HashSet<String>()
        for (spec in allSpecs) {
            val key = fold(spec.name)
            if (claimed.add(key)) put(key, spec)
        }
    }

    private val candidates: List<String> = buildSet {
        for (spec in allSpecs) {
            add(spec.name)
            addAll(spec.aliases)
        }
    }.sortedWith(compareBy<String> { fold(it) }.thenBy { it })

    /** All registered specs, including recorded boundaries, in registration order. */
    fun all(): List<CommandSpec> = allSpecs

    /** Executable specs only; order is preserved. */
    fun available(): List<CommandSpec> = allSpecs.filter { it.available }

    /** Resolve a name or alias regardless of case, or null when unregistered. */
    fun resolve(token: String): CommandSpec? = byToken[fold(token)]

    /**
     * Names and aliases matching [prefix], case-insensitively, sorted and distinct.
     * Recorded boundaries are included so help and completion stay consistent;
     * availability is a separate concern handled by [available].
     */
    fun completions(prefix: String): List<String> =
        if (prefix.isEmpty()) candidates
        else candidates.filter { it.startsWith(prefix, ignoreCase = true) }

    private companion object {
        fun fold(token: String): String = token.lowercase(Locale.ROOT)
    }
}

/** The builtins registered by the shell itself, independent of passthrough commands. */
object ShellCommands {
    fun builtins(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "help",
            group = "Builtins",
            helpLine = "list commands or explain one",
            detail = "With no argument, list every command grouped by area. With a name or alias, show its usage and notes.",
            aliases = setOf("?", "h"),
        ),
        CommandSpec(
            name = "exit",
            group = "Builtins",
            helpLine = "leave the shell",
            detail = "Stop background jobs and close the shell.",
            aliases = setOf("q", "quit"),
        ),
        CommandSpec(
            name = "clear",
            group = "Builtins",
            helpLine = "clear the screen",
            detail = "Clear terminal output. Without a terminal, print nothing.",
        ),
        CommandSpec(
            name = "set",
            group = "Builtins",
            helpLine = "view or change shell settings",
            detail = "Show current settings, or set a named option. Hidden values are never echoed.",
            aliases = setOf("config"),
        ),
        CommandSpec(
            name = "history",
            group = "Builtins",
            helpLine = "show recent commands",
            detail = "Print the command names entered this session, newest last. Arguments and secret inputs are not recorded.",
        ),
        CommandSpec(
            name = "complete",
            group = "Builtins",
            helpLine = "list command names and aliases",
            detail = "List names and aliases starting with the given prefix. The prompt uses the same candidates.",
        ),
        CommandSpec(
            name = "forget",
            group = "Builtins",
            helpLine = "clear session secrets",
            detail = "Forget every secret learned in this session. No peer is removed, no file is changed and no gate is altered.",
        ),
        CommandSpec(
            name = "status",
            group = "Builtins",
            helpLine = "show shell and job status",
            detail = "Show the current target, pinned peer and background job state.",
            aliases = setOf("jobs"),
        ),
    )
}
