package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE tests for the slash-menu projection. Every spec and value below is
 * synthetic. The projection reads no session, sink, terminal or environment.
 */
class SlashMenuProjectionTest {

    private fun spec(
        name: String,
        group: String = "Test",
        helpLine: String = "$name short",
        detail: String = "$name long",
        aliases: Set<String> = emptySet(),
        available: Boolean = true,
    ): CommandSpec = CommandSpec(name, group, helpLine, detail, aliases, available)

    private val fp = "0123456789abcdef".repeat(4) // exactly 64 hex chars

    @Test
    fun `field projection keeps exactly the five menu fields`() {
        val row = slashMenuRows(
            listOf(
                spec(
                    name = "alpha",
                    group = "Group A",
                    helpLine = "do alpha",
                    detail = "SECRET-DETAIL",
                    aliases = setOf("a", "al"),
                    available = false,
                ),
            ),
        ).single()
        assertEquals("alpha", row.name)
        assertEquals("Group A", row.group)
        assertEquals("do alpha", row.helpLine)
        assertEquals(listOf("a", "al"), row.aliases)
        assertFalse(row.available)
        assertEquals(
            setOf("name", "group", "helpLine", "aliases", "available"),
            SlashMenuRow::class.java.declaredFields.map { it.name }.toSet(),
        )
        assertFalse(row.toString().contains("SECRET-DETAIL"))
    }

    @Test
    fun `canonical names dedupe case folded with first spec winning`() {
        val specs = listOf(
            spec("List", helpLine = "first wins", aliases = setOf("ls")),
            spec("list", helpLine = "second", aliases = setOf("l")),
            spec("LIST", helpLine = "third"),
            spec("other", aliases = setOf("LIST", "list", "OTHER")),
        )
        val rows = slashMenuRows(specs)
        assertEquals(listOf("List", "other"), rows.map { it.name })
        assertEquals("first wins", rows.first { it.name == "List" }.helpLine)
        assertEquals(listOf("ls"), rows.first { it.name == "List" }.aliases)
        assertEquals(emptyList<String>(), rows.first { it.name == "other" }.aliases)
    }

    @Test
    fun `rows sort by group then name`() {
        val rows = slashMenuRows(
            listOf(
                spec("zulu", group = "Beta"),
                spec("alpha", group = "Beta"),
                spec("mid", group = "Alpha"),
                spec("beta", group = "Alpha"),
            ),
        )
        assertEquals(listOf("beta", "mid", "alpha", "zulu"), rows.map { it.name })
    }

    @Test
    fun `cap applies the requested limit and the hard ceiling`() {
        val many = (0 until 120).map { spec("cmd$it", group = "Cap") }
        assertEquals(50, DEFAULT_SLASH_MENU_LIMIT)
        assertEquals(100, MAX_SLASH_MENU_ROWS)
        assertEquals(DEFAULT_SLASH_MENU_LIMIT, slashMenuRows(many).size)
        assertEquals(7, slashMenuRows(many, limit = 7).size)
        assertEquals(MAX_SLASH_MENU_ROWS, slashMenuRows(many, limit = 1_000).size)
        assertEquals(0, slashMenuRows(many, limit = 0).size)
        assertEquals(0, slashMenuRows(many, limit = -3).size)
    }

    @Test
    fun `query filters case insensitively over name group help line and aliases`() {
        val specs = listOf(
            spec("upload", group = "Transfer", helpLine = "push files", aliases = setOf("up")),
            spec("download", group = "Transfer", helpLine = "pull files", aliases = setOf("down")),
            spec("status", group = "Builtins", helpLine = "show state", aliases = setOf("jobs")),
        )
        assertEquals(listOf("upload"), slashMenuRows(specs, "UP").map { it.name })
        assertEquals(listOf("status"), slashMenuRows(specs, "BUILTINS").map { it.name })
        assertEquals(listOf("download"), slashMenuRows(specs, "PULL").map { it.name })
        assertEquals(listOf("upload"), slashMenuRows(specs, "up").map { it.name })
        assertEquals(listOf("status"), slashMenuRows(specs, "JOBS").map { it.name })
        assertEquals(specs.size, slashMenuRows(specs).size)
    }

    @Test
    fun `query is never echoed as row content`() {
        val specs = listOf(spec("upload", group = "Transfer", helpLine = "push files", aliases = setOf("up")))
        assertEquals(emptyList<SlashMenuRow>(), slashMenuRows(specs, query = "QUERY-NOT-IN-SPECS"))
        val matched = slashMenuRows(specs, query = "UPLOAD")
        assertEquals(listOf("upload"), matched.map { it.name })
        assertEquals("Transfer", matched.single().group)
        assertEquals("push files", matched.single().helpLine)
        assertEquals(listOf("up"), matched.single().aliases)
        assertFalse(matched.joinToString { it.toString() }.contains("UPLOAD"))
    }

    @Test
    fun `control bytes and 64 hex pins are scrubbed from every text field`() {
        val row = slashMenuRows(
            listOf(
                spec(
                    name = "\u001B" + fp,
                    group = "G\u0007",
                    helpLine = "pin=$fp \u0000 tail",
                    aliases = setOf("a:$fp", "c\u001B"),
                ),
            ),
        ).single()
        assertEquals(fp.take(12), row.name)
        assertEquals("G", row.group)
        assertFalse(row.helpLine.contains(fp))
        assertTrue(row.helpLine.contains(fp.take(12)))
        assertEquals(listOf("a:" + fp.take(12), "c"), row.aliases)
        val fields = listOf(row.name, row.group, row.helpLine) + row.aliases
        assertTrue(fields.all { it.none { ch -> ch.isISOControl() } })
        assertTrue(fields.all { !it.contains(fp) })
        assertEquals(fields, fields.map { ShellRedact.scrub(it, emptyList()) })
    }

    @Test
    fun `unavailable specs are retained as boundary rows`() {
        val rows = slashMenuRows(
            listOf(
                spec("open", available = true),
                spec("parse-qr", available = false),
                spec("bt-sim", group = "Operator", available = false),
            ),
        )
        assertEquals(3, rows.size)
        assertEquals(setOf("open", "parse-qr", "bt-sim"), rows.map { it.name }.toSet())
        assertTrue(rows.first { it.name == "parse-qr" }.available.not())
        assertTrue(rows.first { it.name == "bt-sim" }.available.not())
        assertTrue(rows.first { it.name == "open" }.available)
    }

    @Test
    fun `registered surface carries no version or full pin`() {
        val specs = ShellCommands.builtins() + listOf(
            spec(
                name = "boundary",
                group = "Operator",
                helpLine = "one-shot only (not in shell)",
                detail = "compat v2.2 pin=$fp",
                available = false,
            ),
        )
        val rows = slashMenuRows(specs)
        assertEquals(ShellCommands.builtins().size + 1, rows.size)
        val rendered = rows.joinToString { it.toString() }
        assertFalse(rendered.contains(fp))
        assertFalse(rendered.contains("v2.2"))
        assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(rendered))
        assertFalse(rendered.contains("compat"))
        assertTrue(rendered.none { it.isISOControl() })
    }
}
