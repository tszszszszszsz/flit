package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure help rendering tests. Every assertion uses in-memory registries and
 * injected sinks; no terminal, environment or real command data is involved.
 */
class ShellHelpTest {

    private val helpSpec = CommandSpec(
        name = "help",
        group = "Builtins",
        helpLine = "Show this index or one topic",
        detail = "With no argument, list commands; with a name, show its detail.",
        aliases = setOf("h", "?"),
    )

    private val listSpec = CommandSpec(
        name = "list",
        group = "Download",
        helpLine = "List nearby transfers",
        detail = "Print the numbered transfer table from the last list.",
        aliases = setOf("ls", "dir"),
    )

    private val unavailableSpec = CommandSpec(
        name = "future",
        group = "Operator",
        helpLine = "Unavailable in this slice",
        detail = "Not reachable in this slice.",
        aliases = setOf("later"),
        available = false,
    )

    private val registry = CommandRegistry(listOf(helpSpec, listSpec, unavailableSpec))

    private val ansi = Regex("\u001B\\[[0-9;]*m")

    private fun capture(block: ((String) -> Unit) -> Unit): List<String> {
        val lines = ArrayList<String>()
        block { lines.add(it) }
        return lines
    }

    private fun rowName(line: String): String = line.trimStart().substringBefore(' ')

    @Test
    fun `index covers every available name and alias with its group and help line`() {
        val lines = capture { ShellHelp.index(registry, Theme.PLAIN, it) }

        assertEquals("Commands", lines.first())
        // Two available specs x (canonical + two aliases) + one heading.
        assertEquals(7, lines.size)

        val rows = lines.associateBy { rowName(it) }
        for (name in listOf("help", "h", "?", "list", "ls", "dir")) {
            val row = rows[name] ?: error("missing index row for $name")
            val expected = if (name == "list" || name == "ls" || name == "dir") listSpec else helpSpec
            assertTrue(row.contains(expected.group), "row $name missing group")
            assertTrue(row.contains(expected.helpLine), "row $name missing help line")
        }

        // An unavailable spec and all of its aliases stay out of the index.
        assertFalse(lines.any { it.contains("future") || it.contains("later") })
        assertFalse(lines.any { it.contains(unavailableSpec.helpLine) })
        assertFalse(lines.joinToString("\n").contains('\u001B'))
    }

    @Test
    fun `index on an empty registry emits only the heading`() {
        val lines = capture { ShellHelp.index(CommandRegistry(emptyList()), Theme.PLAIN, it) }
        assertEquals(listOf("Commands"), lines)
    }

    @Test
    fun `topic resolves canonical names and aliases and prints the detail`() {
        for (token in listOf("list", "ls", "dir")) {
            val lines = capture { ShellHelp.topic(token, registry, Theme.PLAIN, it) }
            assertTrue(lines.contains(listSpec.detail), "detail missing for $token")
            assertTrue(lines.contains("Download"), "group missing for $token")
            assertTrue(lines.contains("List nearby transfers"), "help line missing for $token")
            // The rendered heading is the canonical name, never the alias token.
            assertTrue(lines.contains("list"), "canonical heading missing for $token")
        }
        val withAliases = capture { ShellHelp.topic("help", registry, Theme.PLAIN, it) }
        assertTrue(withAliases.any { it.contains("h") && it.contains("?") })
    }

    @Test
    fun `topic returns false for unknown blank and over-long tokens without echoing them`() {
        val unknownTokens = listOf(
            "",
            "   ",
            "nope",
            "listx",
            "definitely-not-a-command",
            "x".repeat(10_000),
        )
        for (token in unknownTokens) {
            val lines = capture { ShellHelp.topic(token, registry, Theme.PLAIN, it) }
            assertFalse(ShellHelp.topic(token, registry, Theme.PLAIN, { }), "unknown token must fail: $token")
            assertEquals(listOf("Unknown command."), lines)
            assertFalse(lines.joinToString("\n").contains('\u001B'))
            if (token.isNotBlank()) {
                assertFalse(lines.any { it.contains(token) }, "unknown token was echoed: $token")
            }
        }
    }

    @Test
    fun `plain help carries no escape version or attribution text`() {
        val index = capture { ShellHelp.index(registry, Theme.PLAIN, it) }
        val topic = capture { ShellHelp.topic("list", registry, Theme.PLAIN, it) }
        val all = (index + topic).joinToString("\n")

        assertFalse(all.contains('\u001B'))
        for (forbidden in listOf("version", "0.3.1", "0.3.2", "v0.3", "AI", "powered by")) {
            assertFalse(all.contains(forbidden), "help leaked forbidden text: $forbidden")
        }
    }

    @Test
    fun `colored help keeps the same text once ansi is stripped`() {
        val colored = Theme(colors = true, interactive = true)

        val plainIndex = capture { ShellHelp.index(registry, Theme.PLAIN, it) }
        val colorIndex = capture { ShellHelp.index(registry, colored, it) }
        assertTrue(colorIndex.joinToString("\n").contains('\u001B'))
        assertEquals(plainIndex, colorIndex.map { ansi.replace(it, "") })

        val plainTopic = capture { ShellHelp.topic("list", registry, Theme.PLAIN, it) }
        val colorTopic = capture { ShellHelp.topic("list", registry, colored, it) }
        assertTrue(colorTopic.joinToString("\n").contains('\u001B'))
        assertEquals(plainTopic, colorTopic.map { ansi.replace(it, "") })
    }
}
