package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PURE tests for the W4 consent guard. Every sink is captured in memory, no
 * network or file is touched, and every canary below is synthetic. The guard is
 * stateless, so a fresh [Sinks] instance is used per call unless a case is
 * explicitly testing that consent is not cached.
 */
class ShellSocialGateGuardTest {

    private class Sinks(answers: List<String> = emptyList()) {
        private val queue = answers.toMutableList()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var reads = 0

        fun io(): ReplIo = ReplIo(
            readLine = {
                reads++
                if (queue.isEmpty()) null else queue.removeAt(0)
            },
            out = { out.add(it) },
            err = { err.add(it) },
        )

        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")
    }

    private companion object {
        val TTY = Theme(colors = false, interactive = true)
        val PLAIN = Theme.PLAIN

        const val CANARY = "TOKEN-CANARY-9f8e7d6c"
        const val VERSION = "v9.9.9"
        const val PIN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val ESC = "\u001B"

        val SECRETS = listOf(CANARY, PIN)
    }

    @Test
    fun `the tier table is closed and covers each registered verb once`() {
        val expected = listOf(
            "circle create", "circle join", "circle post", "circle poll", "circle vote",
            "circle file", "circle receipt", "circle pad", "circle role", "circle kick",
            "circle leave", "circle sync",
            "courier drop", "courier carry", "courier receive", "courier status", "courier sweep",
            "parcel encode", "parcel decode",
            "gates", "trust", "pair",
            "qr", "qr show", "qr scan", "qr add",
            "relay", "relay setup", "relay status",
            "panic", "panic banner", "panic send",
        )
        assertEquals(expected.size, expected.toSet().size)
        assertEquals(expected.toSet(), ShellSocialGateGuard.verbs())

        val partitioned = ShellSocialGateGuard.Tier.entries.flatMap { ShellSocialGateGuard.verbs(it) }
        assertEquals(expected.size, partitioned.size)
        assertEquals(expected.toSet(), partitioned.toSet())
        expected.forEach { assertTrue(ShellSocialGateGuard.tierOf(it) != null, it) }
    }

    @Test
    fun `tier assignment matches the settled W4 decision`() {
        val exchange = setOf(
            "circle create", "circle join", "circle post", "circle poll", "circle vote",
            "circle file", "circle pad", "circle sync", "circle receipt", "courier receive", "pair",
            "qr scan",
        )
        val localWrite = setOf("courier drop", "courier carry", "parcel encode", "parcel decode")
        val read = setOf(
            "courier status", "gates", "qr", "qr show",
            "relay", "relay setup", "relay status", "panic", "panic banner",
        )
        val privileged = setOf("circle role", "trust", "qr add")
        val destructive = setOf("circle kick", "circle leave", "courier sweep", "panic send")

        exchange.forEach { assertEquals(ShellSocialGateGuard.Tier.EXCHANGE, ShellSocialGateGuard.tierOf(it), it) }
        localWrite.forEach { assertEquals(ShellSocialGateGuard.Tier.LOCAL_WRITE, ShellSocialGateGuard.tierOf(it), it) }
        read.forEach { assertEquals(ShellSocialGateGuard.Tier.READ, ShellSocialGateGuard.tierOf(it), it) }
        privileged.forEach { assertEquals(ShellSocialGateGuard.Tier.PRIVILEGED, ShellSocialGateGuard.tierOf(it), it) }
        destructive.forEach { assertEquals(ShellSocialGateGuard.Tier.DESTRUCTIVE, ShellSocialGateGuard.tierOf(it), it) }
    }

    @Test
    fun `rekey and unknown names have no tier and are refused`() {
        assertNull(ShellSocialGateGuard.tierOf("circle rekey"))
        assertNull(ShellSocialGateGuard.tierOf("rekey"))
        assertNull(ShellSocialGateGuard.tierOf("not-a-verb"))
        assertNull(ShellSocialGateGuard.tierOf(listOf("circle", "rekey")))
        assertNull(ShellSocialGateGuard.tierOf(emptyList()))

        listOf("circle rekey", "not-a-verb", "circle post extra").forEach { name ->
            val sinks = Sinks(listOf("y"))
            assertEquals(2, ShellSocialGateGuard.consent(name, sinks.io(), PLAIN, true, SECRETS))
            assertTrue(sinks.joined().contains("unknown action"))
            assertEquals(0, sinks.reads, "unknown verb must not prompt")
        }
    }

    @Test
    fun `read and local write need no confirmation and consume no answer`() {
        listOf(
            "courier drop", "courier carry", "parcel encode", "parcel decode",
            "gates", "relay setup",
        ).forEach { name ->
                val sinks = Sinks(listOf("y"))
                assertEquals(0, ShellSocialGateGuard.consent(name, sinks.io(), PLAIN, false, SECRETS), name)
                assertEquals(0, sinks.reads, name)
                assertEquals(emptyList<String>(), sinks.all(), name)
            }
    }

    @Test
    fun `exchange off tty requires a typed yes`() {
        listOf("circle post", "circle receipt").forEach { name ->
            val without = Sinks()
            assertEquals(2, ShellSocialGateGuard.consent(name, without.io(), PLAIN, false, SECRETS))
            assertTrue(without.joined().contains("--yes"))
            assertEquals(0, without.reads)

            val with = Sinks()
            assertEquals(0, ShellSocialGateGuard.consent(name, with.io(), PLAIN, true, SECRETS))
            assertEquals(emptyList<String>(), with.all())
        }
    }

    @Test
    fun `exchange on tty needs one affirmative answer`() {
        val yes = Sinks(listOf("  YES  "))
        assertEquals(0, ShellSocialGateGuard.consent("circle post", yes.io(), TTY, false, SECRETS))
        assertEquals(1, yes.reads)
        assertTrue(yes.out.size == 1 && yes.out[0].contains("[y/N]"))

        val short = Sinks(listOf("y"))
        assertEquals(0, ShellSocialGateGuard.consent("courier receive", short.io(), TTY, false, SECRETS))

        val no = Sinks(listOf("n"))
        assertEquals(2, ShellSocialGateGuard.consent("circle poll", no.io(), TTY, false, SECRETS))
        assertTrue(no.joined().contains("cancelled"))

        val eof = Sinks(emptyList())
        assertEquals(2, ShellSocialGateGuard.consent("circle vote", eof.io(), TTY, false, SECRETS))
    }

    @Test
    fun `privileged and destructive require a tty even with a typed yes`() {
        listOf("circle kick", "circle role", "courier sweep", "qr add", "trust")
            .forEach { name ->
                val sinks = Sinks()
                assertEquals(2, ShellSocialGateGuard.consent(name, sinks.io(), PLAIN, true, SECRETS), name)
                assertTrue(sinks.joined().contains("tty required"), name)
                assertEquals(0, sinks.reads, name)
            }
    }

    @Test
    fun `panic send accepts typed yes off tty but courier sweep does not`() {
        val panicYes = Sinks()
        assertEquals(0, ShellSocialGateGuard.consent("panic send", panicYes.io(), PLAIN, true, SECRETS))
        assertEquals(emptyList<String>(), panicYes.all())

        val panicNo = Sinks()
        assertEquals(2, ShellSocialGateGuard.consent("panic send", panicNo.io(), PLAIN, false, SECRETS))

        val sweepYes = Sinks()
        assertEquals(2, ShellSocialGateGuard.consent("courier sweep", sweepYes.io(), PLAIN, true, SECRETS))
        assertTrue(sweepYes.joined().contains("tty required"))
    }

    @Test
    fun `tty privileged verbs still need an answer when a yes flag is present`() {
        val refused = Sinks(listOf("n"))
        assertEquals(2, ShellSocialGateGuard.consent("courier sweep", refused.io(), TTY, true, SECRETS))
        assertEquals(1, refused.reads)
        assertTrue(refused.joined().contains("cancelled"))

        val agreed = Sinks(listOf("yes"))
        assertEquals(0, ShellSocialGateGuard.consent("courier sweep", agreed.io(), TTY, false, SECRETS))
    }

    @Test
    fun `consent is never cached across calls`() {
        val sinks = Sinks(listOf("y", "n"))
        assertEquals(0, ShellSocialGateGuard.consent("circle kick", sinks.io(), TTY, false, SECRETS))
        assertEquals(2, ShellSocialGateGuard.consent("circle kick", sinks.io(), TTY, false, SECRETS))
        assertEquals(2, sinks.reads)

        val pipes = Sinks()
        assertEquals(0, ShellSocialGateGuard.consent("circle post", pipes.io(), PLAIN, true, SECRETS))
        assertEquals(2, ShellSocialGateGuard.consent("circle post", pipes.io(), PLAIN, false, SECRETS))
        assertEquals(2, ShellSocialGateGuard.consent("courier sweep", pipes.io(), PLAIN, true, SECRETS))
    }

    @Test
    fun `token form resolves group verbs and detects only a literal yes token`() {
        val yes = Sinks()
        assertEquals(
            0,
            ShellSocialGateGuard.consent(listOf("circle", "post", CANARY, "--yes"), yes.io(), PLAIN, SECRETS),
        )
        assertTrue(yes.all().isEmpty())

        val no = Sinks()
        assertEquals(
            2,
            ShellSocialGateGuard.consent(listOf("circle", "post", CANARY), no.io(), PLAIN, SECRETS),
        )
        assertTrue(no.joined().contains("--yes"))

        val notYes = Sinks()
        assertEquals(
            2,
            ShellSocialGateGuard.consent(listOf("circle", "post", "--yes=$CANARY"), notYes.io(), PLAIN, SECRETS),
        )
    }

    @Test
    fun `fixed messages carry no token pin version tag or esc in plain mode`() {
        val cases = listOf(
            listOf("circle", "post", CANARY, PIN, VERSION, ESC),
            listOf("courier", "sweep", CANARY, PIN, VERSION, ESC),
            listOf("panic", "send", CANARY, PIN, VERSION, ESC),
            listOf("circle", "rekey", CANARY, PIN, VERSION, ESC),
        )
        cases.forEach { tokens ->
            val sinks = Sinks(listOf("n"))
            val status = ShellSocialGateGuard.consent(tokens, sinks.io(), TTY, SECRETS)
            assertEquals(2, status)
            val text = sinks.joined()
            assertFalse(text.contains(CANARY), text)
            assertFalse(text.contains(PIN), text)
            assertFalse(text.contains(VERSION), text)
            assertFalse(text.contains(ESC), text)
            assertFalse(text.contains("rekey"), text)
            assertFalse(text.contains(CANARY.lowercase()), text)
        }
    }

    @Test
    fun `tier lookups are case and separator tolerant but bounded`() {
        assertEquals(ShellSocialGateGuard.Tier.EXCHANGE, ShellSocialGateGuard.tierOf("  CIRCLE  POST "))
        assertEquals(ShellSocialGateGuard.Tier.EXCHANGE, ShellSocialGateGuard.tierOf("circle.post"))
        assertEquals(ShellSocialGateGuard.Tier.DESTRUCTIVE, ShellSocialGateGuard.tierOf(listOf("Courier", "Sweep")))
        assertEquals(ShellSocialGateGuard.Tier.DESTRUCTIVE, ShellSocialGateGuard.tierOf("panic-send"))
        assertNull(ShellSocialGateGuard.tierOf("c".repeat(65)))
        assertNull(ShellSocialGateGuard.tierOf("   "))
    }
}
