package app.flit.share.harness.shell

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure seam tests for the command index: the exact builtin set and its disjoint
 * aliases, case-insensitive resolution, completion candidates, and the boundary
 * between registered and available specs. No sink, socket or secret is involved.
 */
class CommandRegistryTest {

    private fun spec(
        name: String,
        aliases: Set<String> = emptySet(),
        available: Boolean = true,
    ): CommandSpec = CommandSpec(
        name = name,
        group = "Test",
        helpLine = "$name short",
        detail = "$name long",
        aliases = aliases,
        available = available,
    )

    @Test
    fun builtinsAreExactlyTheEightRegisteredNames() {
        val specs = ShellCommands.builtins()
        assertEquals(
            listOf("help", "exit", "clear", "set", "history", "complete", "forget", "status"),
            specs.map { it.name },
        )
        assertTrue(specs.all { it.group == "Builtins" })
        assertTrue(specs.all { it.available })
        assertTrue(specs.all { it.helpLine.isNotBlank() && it.detail.isNotBlank() })
    }

    @Test
    fun builtinAliasesAreDisjointFromNamesAndEachOther() {
        val specs = ShellCommands.builtins()
        val names = specs.map { it.name.lowercase(Locale.ROOT) }.toSet()
        val aliases = specs.flatMap { spec -> spec.aliases.map { it.lowercase(Locale.ROOT) } }

        assertEquals(aliases.size, aliases.toSet().size)
        assertTrue(aliases.none { it in names })

        val expected = mapOf(
            "help" to setOf("?", "h"),
            "exit" to setOf("q", "quit"),
            "set" to setOf("config"),
            "status" to setOf("jobs"),
        )
        specs.forEach { assertEquals(expected[it.name] ?: emptySet(), it.aliases) }
    }

    @Test
    fun builtinTextHasNoVersionClaimOrControlByte() {
        ShellCommands.builtins().forEach { spec ->
            assertTrue(spec.name.none { it.isISOControl() })
            assertTrue(spec.helpLine.none { it.isISOControl() })
            assertTrue(spec.detail.none { it.isISOControl() })
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(spec.helpLine + spec.detail))
        }
    }

    @Test
    fun allKeepsRegistrationOrderAndSnapshotsItsInput() {
        val mutable = mutableListOf(spec("one"), spec("two", available = false))
        val registry = CommandRegistry(mutable)
        mutable.clear()

        assertEquals(listOf("one", "two"), registry.all().map { it.name })
        assertEquals(2, registry.all().size)
    }

    @Test
    fun availableFiltersUnavailableSpecsWhileAllKeepsThem() {
        val registry = CommandRegistry(listOf(spec("a"), spec("b", available = false), spec("c")))
        assertEquals(listOf("a", "b", "c"), registry.all().map { it.name })
        assertEquals(listOf("a", "c"), registry.available().map { it.name })
    }

    @Test
    fun resolveMatchesNamesRegardlessOfCase() {
        val registry = CommandRegistry(ShellCommands.builtins())
        assertEquals("help", registry.resolve("HELP")?.name)
        assertEquals("status", registry.resolve("StAtUs")?.name)
        assertEquals("complete", registry.resolve("COMPLETE")?.name)
        assertEquals("clear", registry.resolve("clear")?.name)
    }

    @Test
    fun resolveMatchesAliasesRegardlessOfCase() {
        val registry = CommandRegistry(ShellCommands.builtins())
        assertEquals("help", registry.resolve("?")?.name)
        assertEquals("help", registry.resolve("H")?.name)
        assertEquals("exit", registry.resolve("quit")?.name)
        assertEquals("exit", registry.resolve("QUIT")?.name)
        assertEquals("set", registry.resolve("CONFIG")?.name)
        assertEquals("status", registry.resolve("Jobs")?.name)
    }

    @Test
    fun resolveReturnsNullForBlankUnknownControlAndOverlongTokens() {
        val registry = CommandRegistry(ShellCommands.builtins())
        assertNull(registry.resolve(""))
        assertNull(registry.resolve("   "))
        assertNull(registry.resolve("missing"))
        assertNull(registry.resolve("\u0000"))
        assertNull(registry.resolve("help\u001B"))
        assertNull(registry.resolve("x".repeat(4096)))
    }

    @Test
    fun resolvePrefersCanonicalNameOverACollidingAlias() {
        val registry = CommandRegistry(
            listOf(
                spec("first", aliases = setOf("shared")),
                spec("shared", aliases = setOf("second")),
            ),
        )
        assertEquals("shared", registry.resolve("SHARED")?.name)
        assertEquals("shared", registry.resolve("second")?.name)
        assertEquals("first", registry.resolve("FIRST")?.name)
    }

    @Test
    fun resolveIncludesRecordedBoundariesButAvailableDoesNot() {
        val registry = CommandRegistry(listOf(spec("rekey", available = false)))
        assertEquals("rekey", registry.resolve("REKEY")?.name)
        assertFalse(registry.resolve("rekey")!!.available)
        assertEquals(emptyList<CommandSpec>(), registry.available())
    }

    @Test
    fun completionsCoverEveryNameAndAliasSortedAndCaseInsensitive() {
        val registry = CommandRegistry(ShellCommands.builtins())
        assertEquals(
            listOf("?", "clear", "complete", "config", "exit", "forget", "h", "help",
                "history", "jobs", "q", "quit", "set", "status"),
            registry.completions(""),
        )
        assertEquals(listOf("h", "help", "history"), registry.completions("H"))
        assertEquals(listOf("q", "quit"), registry.completions("q"))
        assertEquals(listOf("config"), registry.completions("CON"))
    }

    @Test
    fun completionsAreDistinctAndIncludeRecordedBoundaries() {
        val registry = CommandRegistry(
            listOf(
                spec("list", aliases = setOf("ls", "l")),
                spec("ls", aliases = setOf("l")),
                spec("rekey", aliases = setOf("rk"), available = false),
            ),
        )
        assertEquals(listOf("l", "list", "ls", "rekey", "rk"), registry.completions(""))
        assertEquals(listOf("rekey", "rk"), registry.completions("r"))
    }

    @Test
    fun completionsHandleBlankOverlongAndControlPrefixes() {
        val registry = CommandRegistry(ShellCommands.builtins())
        assertEquals(emptyList<String>(), registry.completions(" "))
        assertEquals(emptyList<String>(), registry.completions("missing"))
        assertEquals(emptyList<String>(), registry.completions("x".repeat(4096)))
        assertEquals(emptyList<String>(), registry.completions("\u001B"))
        assertTrue(registry.completions("").none { it.contains('\u001B') || it.contains('\u0000') })
    }
}
