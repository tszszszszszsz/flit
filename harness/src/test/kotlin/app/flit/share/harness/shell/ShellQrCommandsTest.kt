package app.flit.share.harness.shell

import app.flit.share.parseAddCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure tests for the shell QR surface. No camera, socket, file or Gradle task
 * is touched: every code is a pasted string, every sink is an in-memory list,
 * and the theme is PLAIN so no ESC byte can be emitted. The assertions pin the
 * safety contract, not the QR image bytes.
 */
class ShellQrCommandsTest {

    /** Interactive but colour-free: a TTY can consent, yet emits no ESC byte. */
    private val tty = Theme(colors = false, interactive = true)

    private class Sinks(
        private val answers: MutableList<String> = mutableListOf<String>(),
        private val hidden: String? = null,
    ) {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()

        fun io(): ReplIo = ReplIo(
            readLine = { if (answers.isEmpty()) null else answers.removeAt(0) },
            out = { out.add(it) },
            err = { err.add(it) },
            readSecret = hidden?.let { value -> { _: String -> value.toCharArray() } },
        )

        fun all(): List<String> = out + err

        fun joined(): String = all().joinToString("\n")
    }

    @Test
    fun commandsAreExactlyOneQrSpecWithNoVersionPinControlByteOrUri() {
        val specs = ShellQrCommands.commands()
        assertEquals(listOf("qr"), specs.map { it.name })
        assertEquals("Operator", specs.single().group)
        assertTrue(specs.single().available)
        assertEquals(emptySet<String>(), specs.single().aliases)
        val text = specs.single().helpLine + specs.single().detail
        assertTrue(text.isNotBlank())
        assertFalse(text.any { it.isISOControl() })
        assertFalse(text.contains("flit://"))
        assertFalse(text.contains("TOKEN"))
        assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text))
        assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text))
    }

    @Test
    fun authorityAcceptsOnlyTheExactAddAuthority() {
        val fp = hex('A')
        assertTrue(ShellQrCommands.isFlitAddAuthority(pair(fp)))
        assertTrue(ShellQrCommands.isFlitAddAuthority("FLIT://ADD?v=2&ip=192.168.1.20&port=8443"))
        assertFalse(ShellQrCommands.isFlitAddAuthority("flit://pair?v=2&ip=192.168.1.20&port=8443&fp=$fp"))
        assertFalse(ShellQrCommands.isFlitAddAuthority("flit://add.evil?v=2&ip=192.168.1.20&port=8443"))
        assertFalse(ShellQrCommands.isFlitAddAuthority("flit://user@add?v=2&ip=192.168.1.20&port=8443"))
        assertFalse(ShellQrCommands.isFlitAddAuthority("flit://add:443?v=2&ip=192.168.1.20&port=8443"))
        assertFalse(ShellQrCommands.isFlitAddAuthority("flit://add/add?v=2&ip=192.168.1.20&port=8443"))
        assertFalse(ShellQrCommands.isFlitAddAuthority("https://add?v=2"))
        assertFalse(ShellQrCommands.isFlitAddAuthority(""))
        assertFalse(ShellQrCommands.isFlitAddAuthority("flit://add?" + "x".repeat(8 * 1024)))
    }

    @Test
    fun describeProjectsOnlySafeFacts() {
        val fp = hex('B')
        val facts = ShellQrCommands.describe(
            parseAddCode(invite(fp, "CIRCLE-CANARY", "INVITE-CANARY"))!!,
        )
        assertEquals("192.168.1.20:8443", facts.host)
        assertEquals(fp.take(12), facts.fingerprintPrefix)
        assertTrue(facts.isInvite)
        assertFalse(facts.toString().contains(fp))
        assertFalse(facts.toString().contains("INVITE-CANARY"))
        assertFalse(facts.toString().contains("CIRCLE-CANARY"))
    }

    @Test
    fun showRendersAMatrixAndOnlyTheShortFingerprint() {
        val fp = hex('C')
        val token = "TOKEN-CANARY-1234567890"
        val raw = pair(fp, token = token)
        val s = Sinks()
        val status = ShellQrCommands.dispatch(listOf("qr", "show", raw), s.io(), Theme.PLAIN, Session())
        assertEquals(0, status)
        assertTrue(s.out.size > 10)
        assertTrue(s.joined().contains("█"))
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
        assertFalse(s.joined().contains(token))
        assertFalse(s.joined().contains("flit://"))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun showUsesAnInjectedSelfCodeAndRefusesWhenThereIsNone() {
        val fp = hex('D')
        val code = parseAddCode(pair(fp))!!
        val shown = Sinks()
        assertEquals(0, ShellQrCommands.dispatch(
            listOf("qr", "show"), shown.io(), Theme.PLAIN, Session(),
            selfCode = { code },
        ))
        assertTrue(shown.out.isNotEmpty())

        val none = Sinks()
        assertEquals(2, ShellQrCommands.dispatch(
            listOf("qr", "show"), none.io(), Theme.PLAIN, Session(),
        ))
        assertTrue(none.err.isNotEmpty())
    }

    @Test
    fun scanPresentsFactsWithoutChangingTrustOrPinning() {
        val fp = hex('E')
        val token = "TOKEN-CANARY-ABCDEF"
        val session = Session()
        val s = Sinks()
        val status = ShellQrCommands.dispatch(
            listOf("qr", "scan", pair(fp, token = token)), s.io(), Theme.PLAIN, session,
        )
        assertEquals(0, status)
        assertTrue(s.joined().contains("192.168.1.20:8443"))
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
        assertFalse(s.joined().contains(token))
        assertFalse(s.joined().contains("flit://"))
        assertNull(session.state.currentPeerFp)
        assertNull(session.state.currentTarget)
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun scanReadsAHiddenPastedCodeWhenNoArgumentIsGiven() {
        val fp = hex('F')
        val s = Sinks(hidden = pair(fp))
        assertEquals(0, ShellQrCommands.dispatch(listOf("qr", "scan"), s.io(), Theme.PLAIN, Session()))
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
    }

    @Test
    fun scanReadsOnePlainLineWhenNoHiddenSeamIsProvided() {
        val fp = hex('0')
        val s = Sinks(answers = mutableListOf(pair(fp)))
        assertEquals(0, ShellQrCommands.dispatch(listOf("qr", "scan"), s.io(), Theme.PLAIN, Session()))
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
    }

    @Test
    fun retiredPairAuthorityIsRefusedBeforeTheCoreParserSeesIt() {
        val fp = hex('1')
        val retired = "flit://pair?v=2&ip=192.168.1.20&port=8443&fp=$fp"
        // The core parser is deliberately tolerant of the retired authority.
        assertTrue(parseAddCode(retired) != null)
        val s = Sinks()
        assertEquals(2, ShellQrCommands.dispatch(
            listOf("qr", "scan", retired), s.io(), Theme.PLAIN, Session(),
        ))
        assertTrue(s.joined().contains("unsupported pairing authority"))
        assertFalse(s.joined().contains(fp))
    }

    @Test
    fun offLanRelayCodeAndMalformedCodesAreRefusedWithFixedBodies() {
        val fp = hex('2')
        val offLan = "flit://add?v=2&relay=relay.example.com:53317&fp=$fp"
        val cases = listOf(
            offLan,
            "flit://add?v=2&ip=8.8.8.8&port=8443&fp=$fp",
            "flit://add?",
            "flit://add?v=2&ip=192.168.1.20&port=99999&fp=$fp",
        )
        cases.forEach { raw ->
            val s = Sinks()
            assertEquals(2, ShellQrCommands.dispatch(
                listOf("qr", "scan", raw), s.io(), Theme.PLAIN, Session(),
            ))
            assertTrue(s.err.isNotEmpty())
            assertFalse(s.joined().contains("CANARY"))
            assertFalse(s.joined().contains(fp))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
    }

    @Test
    fun addRefusesAPipedYesOffTTYWithoutWritingAPin() {
        val fp = hex('3')
        val session = Session()
        val writes = mutableListOf<QrPin>()
        val s = Sinks(answers = mutableListOf("yes"))
        val status = ShellQrCommands.dispatch(
            listOf("qr", "add", pair(fp), "--yes"), s.io(), Theme.PLAIN, session,
            sink = { writes.add(it) },
        )
        assertEquals(2, status)
        assertEquals(emptyList<QrPin>(), writes)
        assertNull(session.state.currentPeerFp)
        assertNull(session.state.currentTarget)
        assertTrue(s.joined().contains("tty required for this action"))
        assertFalse(s.joined().contains(fp))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun addDeclinesNonAffirmativeAnswersOnTTYWithoutWritingAPin() {
        val fp = hex('3')
        for (answer in listOf<String?>(null, "", "no", "yeah", "YES PLEASE", "1")) {
            val session = Session()
            val writes = mutableListOf<QrPin>()
            val answers = mutableListOf<String>()
            if (answer != null) answers.add(answer)
            val s = Sinks(answers = answers)
            val status = ShellQrCommands.dispatch(
                listOf("qr", "add", pair(fp), "--yes"), s.io(), tty, session,
                sink = { writes.add(it) },
            )
            assertEquals(2, status)
            assertEquals(emptyList<QrPin>(), writes)
            assertNull(session.state.currentPeerFp)
            assertNull(session.state.currentTarget)
            assertFalse(s.joined().contains(fp))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
    }

    @Test
    fun addWritesThePinOnlyAfterATtyAffirmativeAnswer() {
        val fp = hex('4')
        val session = Session()
        val writes = mutableListOf<QrPin>()
        val s = Sinks(answers = mutableListOf(" Yes "))
        val status = ShellQrCommands.dispatch(
            listOf("qr", "add", pair(fp, alias = "bravo")), s.io(), tty, session,
            sink = { writes.add(it) },
        )
        assertEquals(0, status)
        assertEquals(1, writes.size)
        assertEquals(fp, writes.single().fingerprint)
        assertEquals("bravo", writes.single().alias)
        assertEquals("192.168.1.20", writes.single().host)
        assertEquals(8443, writes.single().port)
        assertEquals(fp, session.state.currentPeerFp)
        assertEquals("192.168.1.20:8443", session.state.currentTarget)
        assertTrue(s.joined().contains(fp.take(12)))
        assertFalse(s.joined().contains(fp))
    }

    @Test
    fun addRefusesInviteCodesAndCodesWithoutADeviceIdentity() {
        val fp = hex('5')
        val inviteSinks = Sinks(answers = mutableListOf("yes"))
        val inviteSession = Session()
        val inviteWrites = mutableListOf<QrPin>()
        assertEquals(2, ShellQrCommands.dispatch(
            listOf("qr", "add", invite(fp, "CIRCLE-X", "INVITE-CANARY")),
            inviteSinks.io(), Theme.PLAIN, inviteSession, sink = { inviteWrites.add(it) },
        ))
        assertEquals(emptyList<QrPin>(), inviteWrites)
        assertNull(inviteSession.state.currentPeerFp)
        assertFalse(inviteSinks.joined().contains("INVITE-CANARY"))

        val noFpSinks = Sinks(answers = mutableListOf("yes"))
        val noFpSession = Session()
        val noFpWrites = mutableListOf<QrPin>()
        val noFpCode = "flit://add?v=2&ip=192.168.1.20&port=8443&alias=noid"
        assertEquals(2, ShellQrCommands.dispatch(
            listOf("qr", "add", noFpCode), noFpSinks.io(), Theme.PLAIN, noFpSession,
            sink = { noFpWrites.add(it) },
        ))
        assertEquals(emptyList<QrPin>(), noFpWrites)
        assertNull(noFpSession.state.currentPeerFp)

        val shortFpSinks = Sinks(answers = mutableListOf("yes"))
        val shortFpSession = Session()
        val shortFpWrites = mutableListOf<QrPin>()
        val shortFpCode = "flit://add?v=2&ip=192.168.1.20&port=8443&fp=ABCD"
        assertEquals(2, ShellQrCommands.dispatch(
            listOf("qr", "add", shortFpCode), shortFpSinks.io(), Theme.PLAIN, shortFpSession,
            sink = { shortFpWrites.add(it) },
        ))
        assertEquals(emptyList<QrPin>(), shortFpWrites)
        assertNull(shortFpSession.state.currentPeerFp)
    }

    @Test
    fun aFailingSinkFailsClosedWithoutTouchingSessionOrEchoingTheFailure() {
        val fp = hex('6')
        val session = Session()
        val s = Sinks(answers = mutableListOf("yes"))
        val status = ShellQrCommands.dispatch(
            listOf("qr", "add", pair(fp)), s.io(), tty, session,
            sink = { throw IllegalStateException("SINK-CANARY") },
        )
        assertEquals(2, status)
        assertNull(session.state.currentPeerFp)
        assertTrue(s.joined().contains("could not store pin"))
        assertFalse(s.joined().contains("SINK-CANARY"))
        assertFalse(s.joined().contains(fp))
    }

    @Test
    fun missingOrUnknownSubcommandsReturnFixedRefusalsWithoutEcho() {
        val canary = "CANARY-DO-NOT-ECHO"
        for (tokens in listOf(
            listOf("qr"),
            listOf("qr", canary),
            listOf(canary, "show"),
            listOf("qr", "scan"),
        )) {
            val s = Sinks()
            assertEquals(2, ShellQrCommands.dispatch(tokens, s.io(), Theme.PLAIN, Session()))
            assertTrue(s.err.isNotEmpty())
            assertFalse(s.joined().contains("CANARY"))
            assertTrue(s.all().none { it.contains('\u001B') })
        }
    }

    @Test
    fun noQrOutputCarriesATokenFullPinVersionClaimOrEscape() {
        val fp = hex('7')
        val token = "TOKEN-CANARY-9f8e7d21"
        val versionLike = "v9.9.9-canary"
        val raw = pair(fp, alias = versionLike, token = token)
        val collected = ArrayList<String>()

        val showSinks = Sinks()
        ShellQrCommands.dispatch(listOf("qr", "show", raw), showSinks.io(), Theme.PLAIN, Session())
        collected.addAll(showSinks.all())

        val scanSinks = Sinks()
        ShellQrCommands.dispatch(listOf("qr", "scan", raw), scanSinks.io(), Theme.PLAIN, Session())
        collected.addAll(scanSinks.all())

        val addSinks = Sinks(answers = mutableListOf("yes"))
        ShellQrCommands.dispatch(listOf("qr", "add", raw), addSinks.io(), tty, Session())
        collected.addAll(addSinks.all())

        val unknownSinks = Sinks()
        ShellQrCommands.dispatch(listOf("qr", "BOGUS-$token"), unknownSinks.io(), Theme.PLAIN, Session())
        collected.addAll(unknownSinks.all())

        assertTrue(collected.isNotEmpty())
        assertTrue(collected.none { it.contains('\u001B') })
        assertFalse(collected.any { it.contains(token) })
        assertFalse(collected.any { it.contains(versionLike) })
        assertFalse(collected.any { it.contains("flit://") })
        assertFalse(collected.any { it.contains(fp) })
    }

    private companion object {
        /** 64 uppercase hex characters from one repeated nibble. */
        fun hex(nibble: Char): String = nibble.toString().repeat(64)

        fun pair(
            fp: String,
            alias: String = "alpha",
            token: String? = null,
        ): String = buildString {
            append("flit://add?v=2&ip=192.168.1.20&port=8443&tls=1&fp=").append(fp)
            append("&alias=").append(alias)
            if (token != null) append("&token=").append(token)
        }

        fun invite(fp: String, circle: String, invite: String): String =
            "flit://add?v=3&ip=192.168.1.20&port=8443&fp=$fp&circle=$circle&invite=$invite"
    }
}
