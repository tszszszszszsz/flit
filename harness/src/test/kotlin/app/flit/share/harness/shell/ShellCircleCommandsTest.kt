package app.flit.share.harness.shell

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure tests for the circle command surface. Every call to the seam is an
 * injected lambda: no socket, key file, identity or one-shot process is touched.
 * The plain theme is used throughout, so no ESC byte may appear and a full pin
 * or a bearer invite must never reach either sink.
 */
class ShellCircleCommandsTest {

    private class Sinks {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var answer: String? = null

        fun io(): ReplIo = ReplIo(
            readLine = { answer },
            out = { out.add(it) },
            err = { err.add(it) },
        )

        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")
    }

    private class Seam {
        val calls = mutableListOf<List<String>>()
        var result: Int = 0
        var failure: String? = null

        val call: (List<String>) -> Int = { argv ->
            calls.add(argv)
            failure?.let { throw IllegalStateException(it) }
            result
        }
    }

    private val ttyPlain = Theme(colors = false, interactive = true)
    private val fp = "a".repeat(64)
    private val invite = "INVITE-CANARY-9f82c1"

    private fun dispatch(
        tokens: List<String>,
        sinks: Sinks,
        theme: Theme = Theme.PLAIN,
        session: Session = Session(),
        seam: Seam = Seam(),
    ): Pair<Int, Seam> = runBlocking {
        val status = ShellCircleCommands.dispatch(tokens, sinks.io(), theme, session, seam.call)
        status to seam
    }

    @Test
    fun commandsAreExactlyTheTwelveCircleSpecsInOrder() {
        val specs = ShellCircleCommands.commands()
        assertEquals(
            listOf(
                "create", "join", "post", "poll", "vote", "file",
                "receipt", "pad", "role", "kick", "leave", "sync",
            ),
            specs.map { it.name },
        )
        assertTrue(specs.all { it.group == "Circle" })
        assertTrue(specs.all { it.available })
        assertTrue(specs.all { it.aliases.isEmpty() })
        assertFalse(specs.any { it.name.equals("rekey", ignoreCase = true) })
    }

    @Test
    fun helpTextHasNoVersionPinUriControlByteOrSlogan() {
        ShellCircleCommands.commands().forEach { spec ->
            val text = spec.helpLine + spec.detail
            assertTrue(text.isNotBlank())
            assertFalse(text.any { it.isISOControl() })
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text))
            assertFalse(text.contains("flit://"))
            assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text))
            assertFalse(text.contains(invite))
        }
    }

    @Test
    fun postBuildsCanonicalArgvAndDoesNotForwardYes() {
        val s = Sinks()
        val (status, seam) = dispatch(listOf("post", "--text", "hello world", "--yes"), s)
        assertEquals(0, status)
        assertEquals(listOf(listOf("circle", "post", "--text", "hello world")), seam.calls)
        assertTrue(s.all().isEmpty())
    }

    @Test
    fun explicitCirclePrefixBuildsTheSameArgv() {
        val s = Sinks()
        val (status, seam) = dispatch(
            listOf("circle", "post", "--text", "hello", "--yes"), s,
        )
        assertEquals(0, status)
        assertEquals(listOf(listOf("circle", "post", "--text", "hello")), seam.calls)
    }

    @Test
    fun joinCarriesTheHostAndTypedFpWithoutEchoingTheInvite() {
        val s = Sinks()
        val (status, seam) = dispatch(
            listOf(
                "join", "--host", "192.0.2.7", "--circle", "room",
                "--invite", invite, "--host-fp", fp, "--yes",
            ),
            s,
        )
        assertEquals(0, status)
        assertEquals(
            listOf(
                listOf(
                    "circle", "join", "--host", "192.0.2.7", "--circle", "room",
                    "--invite", invite, "--host-fp", fp,
                ),
            ),
            seam.calls,
        )
        assertFalse(s.joined().contains(invite))
        assertFalse(s.joined().contains(fp))
        assertFalse(s.joined().contains('\u001B'))
    }

    @Test
    fun pollKeepsRepeatedOptionsInTypedOrder() {
        val s = Sinks()
        val (status, seam) = dispatch(
            listOf("poll", "--text", "where", "--option", "A", "--option", "B", "--option", "C", "--yes"),
            s,
        )
        assertEquals(0, status)
        assertEquals(
            listOf(
                listOf(
                    "circle", "poll", "--text", "where",
                    "--option", "A", "--option", "B", "--option", "C",
                ),
            ),
            seam.calls,
        )
    }

    @Test
    fun inlineFlagValuesAreNormalisedToTwoArgvTokens() {
        val s = Sinks()
        val (status, seam) = dispatch(
            listOf("post", "--text=inline", "--circle=room", "--yes"), s,
        )
        assertEquals(0, status)
        assertEquals(
            listOf(listOf("circle", "post", "--text", "inline", "--circle", "room")),
            seam.calls,
        )
    }

    @Test
    fun padKeepsItsSubverbAndFlagsInCanonicalOrder() {
        val s = Sinks()
        val (status, seam) = dispatch(
            listOf("pad", "put", "--key", "topic", "--text", "note", "--yes"), s,
        )
        assertEquals(0, status)
        assertEquals(
            listOf(listOf("circle", "pad", "put", "--key", "topic", "--text", "note")),
            seam.calls,
        )
    }

    @Test
    fun syncNeedsConsentAndCanRunWhenYesIsTyped() {
        val s = Sinks()
        val no = dispatch(listOf("sync"), s)
        assertEquals(2, no.first)
        assertTrue(no.second.calls.isEmpty())

        val s2 = Sinks()
        val yes = dispatch(listOf("sync", "--yes"), s2)
        assertEquals(0, yes.first)
        assertEquals(listOf(listOf("circle", "sync")), yes.second.calls)
    }

    @Test
    fun missingOrUnknownVerbIsRefusedWithOneFixedLineAndNoEcho() {
        val s = Sinks()
        val (status, seam) = dispatch(listOf("bogus-canary-token", "--text", "x"), s)
        assertEquals(2, status)
        assertTrue(seam.calls.isEmpty())
        assertEquals(listOf("unknown circle command"), s.err)
        assertFalse(s.joined().contains("bogus-canary-token"))
    }

    @Test
    fun rekeyHasNoVerbAndIsRefusedWithoutEcho() {
        val s = Sinks()
        val (status, seam) = dispatch(listOf("circle", "rekey", "--gen", "2"), s)
        assertEquals(2, status)
        assertTrue(seam.calls.isEmpty())
        assertEquals(listOf("unknown circle command"), s.err)
        assertFalse(s.joined().contains("rekey"))
    }

    @Test
    fun emptyTokensAreRefused() {
        val s = Sinks()
        val (status, seam) = dispatch(emptyList(), s)
        assertEquals(2, status)
        assertTrue(seam.calls.isEmpty())
        assertEquals(listOf("unknown circle command"), s.err)
    }

    @Test
    fun unknownOrValuelessFlagRefusesWithoutEchoingTheFlag() {
        val s = Sinks()
        val (status, seam) = dispatch(listOf("post", "--secret-flag-canary", "v", "--yes"), s)
        assertEquals(2, status)
        assertTrue(seam.calls.isEmpty())
        assertEquals(listOf("invalid circle arguments"), s.err)
        assertFalse(s.joined().contains("secret-flag-canary"))

        val s2 = Sinks()
        val noValue = dispatch(listOf("post", "--text", "--yes"), s2)
        assertEquals(2, noValue.first)
        assertTrue(noValue.second.calls.isEmpty())
    }

    @Test
    fun conflictingSingleValueFlagRefusesWithoutCallingTheSeam() {
        val s = Sinks()
        val (status, seam) = dispatch(
            listOf("post", "--text", "one", "--text", "two", "--yes"), s,
        )
        assertEquals(2, status)
        assertTrue(seam.calls.isEmpty())
        assertEquals(listOf("invalid circle arguments"), s.err)
        assertFalse(s.joined().contains("one"))
        assertFalse(s.joined().contains("two"))
    }

    @Test
    fun unsafeValuesAreRefusedWithoutCallingTheSeam() {
        val control = Sinks()
        val a = dispatch(listOf("post", "--text", "bad\u001Btext", "--yes"), control)
        assertEquals(2, a.first)
        assertTrue(a.second.calls.isEmpty())
        assertFalse(control.joined().contains('\u001B'))

        val uri = Sinks()
        val b = dispatch(listOf("join", "--invite", "flit://get?t=canary", "--yes"), uri)
        assertEquals(2, b.first)
        assertTrue(b.second.calls.isEmpty())

        val shortFp = Sinks()
        val c = dispatch(listOf("join", "--host-fp", "deadbeef", "--yes"), shortFp)
        assertEquals(2, c.first)
        assertTrue(c.second.calls.isEmpty())

        val oversized = Sinks()
        val d = dispatch(listOf("post", "--text", "x".repeat(4200), "--yes"), oversized)
        assertEquals(2, d.first)
        assertTrue(d.second.calls.isEmpty())
    }

    @Test
    fun strayBareTokenOutsidePadIsRefusedWithoutEcho() {
        val s = Sinks()
        val (status, seam) = dispatch(listOf("post", "stray-canary", "--yes"), s)
        assertEquals(2, status)
        assertTrue(seam.calls.isEmpty())
        assertFalse(s.joined().contains("stray-canary"))
    }

    @Test
    fun privilegedVerbsRefuseOffTTyEvenWithYes() {
        listOf("role", "kick", "leave").forEach { verb ->
            val s = Sinks()
            val (status, seam) = dispatch(
                listOf(verb, "--target", fp, "--yes"), s,
            )
            assertEquals(2, status, verb)
            assertTrue(seam.calls.isEmpty(), verb)
            assertEquals(listOf("this circle action requires an interactive terminal"), s.err, verb)
            assertFalse(s.joined().contains(fp), verb)
            assertFalse(s.joined().contains('\u001B'), verb)
        }
    }

    @Test
    fun ttyAffirmativeGrantsConsentAndNegativeOrEofDeclines() {
        val yesSinks = Sinks().apply { answer = "YES" }
        val yes = dispatch(listOf("kick", "--target", fp), yesSinks, ttyPlain)
        assertEquals(0, yes.first)
        assertEquals(listOf(listOf("circle", "kick", "--target", fp)), yes.second.calls)

        val noSinks = Sinks().apply { answer = "no" }
        val no = dispatch(listOf("kick", "--target", fp), noSinks, ttyPlain)
        assertEquals(2, no.first)
        assertTrue(no.second.calls.isEmpty())
        assertTrue(noSinks.joined().contains("cancelled; nothing published"))

        val eofSinks = Sinks()
        val eof = dispatch(listOf("leave"), eofSinks, ttyPlain)
        assertEquals(2, eof.first)
        assertTrue(eof.second.calls.isEmpty())
        assertTrue(eofSinks.joined().contains("cancelled; nothing published"))
    }

    @Test
    fun consentIsPerCallAndNeverCached() {
        val first = Sinks().apply { answer = "yes" }
        val a = dispatch(listOf("leave"), first, ttyPlain)
        assertEquals(0, a.first)

        val second = Sinks().apply { answer = "n" }
        val b = dispatch(listOf("leave"), second, ttyPlain)
        assertEquals(2, b.first)
        assertTrue(b.second.calls.isEmpty())
    }

    @Test
    fun seamStatusIsPropagatedAndSeamFailureIsFixed() {
        val ok = Seam().apply { result = 7 }
        val status = runBlocking {
            ShellCircleCommands.dispatch(
                listOf("post", "--text", "x", "--yes"), Sinks().io(), Theme.PLAIN, Session(), ok.call,
            )
        }
        assertEquals(7, status)

        val s = Sinks()
        val broken = Seam().apply { failure = "invite=$invite fp=$fp" }
        val failed = dispatch(listOf("post", "--text", "x", "--yes"), s, seam = broken)
        assertEquals(1, failed.first)
        assertEquals(listOf("circle command failed"), s.err)
        assertFalse(s.joined().contains(invite))
        assertFalse(s.joined().contains(fp))
        assertFalse(s.joined().contains('\u001B'))
    }

    @Test
    fun cancellationFromConsentOrSeamPropagates() {
        val cancelledIo = ReplIo(
            readLine = { throw CancellationException("stop") },
            out = { },
            err = { },
        )
        runBlocking {
            assertFailsWith<CancellationException> {
                ShellCircleCommands.dispatch(
                    listOf("kick", "--target", fp), cancelledIo, ttyPlain, Session(), { 0 },
                )
            }
        }
        runBlocking {
            assertFailsWith<CancellationException> {
                ShellCircleCommands.dispatch(
                    listOf("post", "--text", "x", "--yes"), Sinks().io(), Theme.PLAIN, Session(),
                    { throw CancellationException("stop") },
                )
            }
        }
    }

    @Test
    fun sessionSecretsAndVersionClaimsNeverReachEitherSink() {
        val session = Session(
            app.flit.share.harness.shell.SessionState(
                currentCircleId = "room",
                currentPeerFp = fp,
            ),
        )
        val s = Sinks()
        val (status, _) = dispatch(
            listOf("post", "--text", "release 0.3.2", "--yes"), s, session = session,
        )
        assertEquals(0, status)
        assertFalse(s.joined().contains(fp))
        assertFalse(s.joined().contains("0.3.2"))
        assertFalse(s.joined().contains('\u001B'))
    }
}
