package app.flit.share.harness.shell

import app.flit.share.harness.shell.Control.CONTINUE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE cross-seam integration test for the interactive shell skeleton.
 *
 * One input line travels through the real production seams in order:
 *
 * 1. [Repl.step] calls [ShellLine.tokenize] on the line;
 * 2. the injected dispatch stub resolves the first token with
 *    [CommandRegistry.resolve];
 * 3. the stub calls [ShellHelp.index] / [ShellHelp.topic] with [Theme.PLAIN];
 * 4. the injected sinks pass every emitted line through [ShellRedact.scrub]
 *    before recording it -- the same choke point a real launcher wires in.
 *
 * Nothing here reads a terminal, environment, clock, stdin or network, and no
 * real secret is used. The final assertion is over the single combined output
 * stream: it must carry no ESC byte, no version/tag claim and no secret value.
 */
class ShellIntegrationTest {

    private val theme = Theme.PLAIN

    // Synthetic bearer values and pins. They are never asserted in clear text.
    private val liveToken = "LIVE-TOKEN-4c1d9e2f"
    private val sessionSecret = "s3cr3t-session-7b"
    private val registeredPin = "0123456789abcdef".repeat(4) // exactly 64 hex
    private val unregisteredPin = "abcdef0123456789".repeat(4) // shortened to 12
    private val secrets = setOf(liveToken, sessionSecret, registeredPin)

    // A pasted ticket: token field and 64-hex pin must disappear on scrub.
    private val ticket =
        "flit://get?h=10.0.0.7&p=53317&s=1&f=$unregisteredPin&t=$liveToken&a=desk"

    // Hostile command output: secrets, a ticket, a pin and terminal control bytes.
    private val hostileOutput =
        "get $ticket pin=$registeredPin short=$unregisteredPin token=$sessionSecret \u001B[31m\u0007"

    private val listSpec = CommandSpec(
        name = "list",
        group = "Download",
        helpLine = "list transfers",
        detail = "Print the numbered transfer table.",
        aliases = setOf("ls", "dir"),
    )

    private val registry = CommandRegistry(ShellCommands.builtins() + listSpec)

    /** Records only scrubbed bytes, mirroring a launcher's redaction choke point. */
    private class Recorder(private val secrets: Collection<String>) {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()

        fun io(readLine: () -> String? = { null }): ReplIo = ReplIo(
            readLine = readLine,
            out = { out += ShellRedact.scrub(it, secrets) },
            err = { err += ShellRedact.scrub(it, secrets) },
        )

        fun combined(): String = (out + err).joinToString("\n")
    }

    private fun recorder(): Recorder = Recorder(secrets)

    /** Dispatch stub: resolve -> ShellHelp, with optional hostile command output. */
    private fun composingDispatch(hostile: String? = null): (List<String>, ReplIo) -> Int =
        { tokens, io ->
            val spec = registry.resolve(tokens[0])
            when (spec?.name) {
                null -> 7 // unknown: no echo, no secret can leak through an error path
                "help" -> {
                    if (tokens.size > 1) {
                        if (ShellHelp.topic(tokens[1], registry, theme, io.out)) 0 else 7
                    } else {
                        ShellHelp.index(registry, theme, io.out)
                        0
                    }
                }
                else -> {
                    if (hostile != null) io.out(hostile)
                    else ShellHelp.topic(spec.name, registry, theme, io.out)
                    0
                }
            }
        }

    private fun assertPlainAndSafe(combined: String) {
        assertFalse(combined.contains('\u001B'), "ESC byte in combined output: $combined")
        // '\n' is only the join separator here; every emitted line is control-free.
        assertTrue(combined.none { it.isISOControl() && it != '\n' }, "control byte in combined output")
        for (secret in secrets) {
            assertFalse(combined.contains(secret), "secret leaked into combined output: $secret")
        }
        assertFalse(combined.contains(liveToken), "ticket token leaked")
        assertFalse(combined.contains(registeredPin), "full registered pin leaked")
        assertFalse(combined.contains(unregisteredPin), "full unregistered pin leaked")
        for (claim in listOf("0.3.1", "0.3.2", "v0.3", "version", "powered by")) {
            assertFalse(combined.contains(claim), "version/tag claim leaked: $claim")
        }
    }

    @Test
    fun `quoted help line tokenizes resolves dispatches and renders a topic in plain`() {
        val line = "help \"list\""
        assertEquals(listOf("help", "list"), ShellLine.tokenize(line))

        val rec = recorder()
        val repl = Repl(registry, composingDispatch(), rec.io(), theme, "flit")

        val outcome = repl.step(line)
        assertEquals(0, outcome.status)
        assertEquals(CONTINUE, outcome.control)

        val combined = rec.combined()
        assertTrue(combined.contains("list"), "canonical heading missing")
        assertTrue(combined.contains("Download"), "group missing")
        assertTrue(combined.contains(listSpec.helpLine), "help line missing")
        assertTrue(combined.contains(listSpec.detail), "detail missing")
        assertFalse(combined.contains("Unknown command."), "unexpected unknown reply")
        assertPlainAndSafe(combined)
    }

    @Test
    fun `alias token resolves to the canonical help topic without echoing the alias`() {
        val rec = recorder()
        val repl = Repl(registry, composingDispatch(), rec.io(), theme, "flit")

        assertEquals(0, repl.step("help ls").status)
        assertEquals(0, repl.step("help dir").status)

        val combined = rec.combined()
        assertTrue(combined.contains(listSpec.detail))
        assertFalse(combined.contains("Unknown command."))
        assertPlainAndSafe(combined)
    }

    @Test
    fun `bare help line renders the full index from the tokenized line`() {
        val rec = recorder()
        val repl = Repl(registry, composingDispatch(), rec.io(), theme, "flit")

        assertEquals(0, repl.step("help").status)

        val combined = rec.combined()
        assertTrue(combined.contains("Commands"))
        for (name in listOf("help", "exit", "clear", "set", "history", "complete", "status", "list", "ls", "dir")) {
            assertTrue(combined.contains(name), "index row missing for $name")
        }
        assertPlainAndSafe(combined)
    }

    @Test
    fun `hostile dispatch output is scrubbed before it reaches the sinks`() {
        val rec = recorder()
        val repl = Repl(registry, composingDispatch(hostileOutput), rec.io(), theme, "flit")

        assertEquals(0, repl.step("status").status)

        val combined = rec.combined()
        assertFalse(combined.contains(liveToken))
        assertFalse(combined.contains(sessionSecret))
        assertFalse(combined.contains(registeredPin))
        assertFalse(combined.contains(unregisteredPin))
        assertTrue(combined.contains("t=${ShellRedact.MASK}"), "ticket token field not masked")
        assertTrue(combined.contains(ShellRedact.shortFp(unregisteredPin)), "pin not shortened to 12 chars")
        assertTrue(combined.contains(ShellRedact.MASK), "mask missing")
        assertPlainAndSafe(combined)
    }

    @Test
    fun `combined output of a full composed session carries no version tag secret or escape`() {
        val rec = recorder()
        val repl = Repl(registry, composingDispatch(hostileOutput), rec.io(), theme, "flit")

        val lines = listOf(
            "   ",            // blank: no dispatch
            "# note",         // comment: no dispatch
            "help",           // index
            "help 'status'",  // single-quoted topic
            "status",         // hostile command output
            "bogus argument", // unknown: no echo
            "x".repeat(ShellLine.MAX_LINE_LENGTH + 1), // over-long: rejected
        )
        val outcomes = lines.map(repl::step)
        assertTrue(outcomes.all { it.control == CONTINUE })

        val combined = rec.combined()
        assertTrue(combined.contains("Commands"))
        assertFalse(combined.contains(listSpec.detail)) // status topic, not list
        assertTrue(combined.contains(ShellRedact.shortFp(unregisteredPin)))
        assertPlainAndSafe(combined)
    }

    @Test
    fun `blank comment and over long lines never reach dispatch`() {
        var calls = 0
        val rec = recorder()
        val counting: (List<String>, ReplIo) -> Int = { _, _ -> calls++; 0 }
        val repl = Repl(registry, counting, rec.io(), theme, "flit")

        for (line in listOf("", "  \t ", "# comment", "  # comment", "x".repeat(ShellLine.MAX_LINE_LENGTH + 1))) {
            assertEquals(0, repl.step(line).status)
        }

        assertEquals(0, calls)
        assertEquals("", rec.combined())
        assertPlainAndSafe(rec.combined())
    }
}
