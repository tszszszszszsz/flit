package app.flit.share.harness.shell

import app.flit.share.protocol.model.PanicAlert
import app.flit.share.protocol.panic.PanicCore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure tests for the shell panic surface. No socket, file, Gradle task or
 * process exit is involved: `call` is an in-memory recorder and every sink is a
 * list. The plain theme is used unless a test explicitly checks styling, so an
 * ESC byte can never be emitted. These assertions pin the informational
 * contract, not transport behavior.
 */
class ShellPanicCommandsTest {

    private fun hex(ch: Char): String = ch.toString().repeat(64)

    private class Sinks(private val answers: List<String> = emptyList()) {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val queue = answers.toMutableList()

        fun io(): ReplIo = ReplIo(
            readLine = { if (queue.isEmpty()) null else queue.removeAt(0) },
            out = { out.add(it) },
            err = { err.add(it) },
        )

        fun all(): List<String> = out + err

        fun joined(): String = all().joinToString("\n")
    }

    private class Seam(private val status: Int = 0, private val failure: Throwable? = null) {
        val calls = mutableListOf<List<String>>()

        val call: (List<String>) -> Int = { argv ->
            calls += argv
            failure?.let { throw it }
            status
        }
    }

    @Test
    fun commandsAreExactlyOnePanicSpecWithNoVersionPinControlByteOrDeliveryClaim() {
        val specs = ShellPanicCommands.commands()
        assertEquals(listOf("panic"), specs.map { it.name })
        assertEquals("Operator", specs.single().group)
        assertTrue(specs.single().available)
        assertEquals(emptySet<String>(), specs.single().aliases)
        val text = specs.single().helpLine + specs.single().detail
        assertTrue(text.isNotBlank())
        assertFalse(text.any { it.isISOControl() })
        assertFalse(text.contains("flit://"))
        assertFalse(text.contains("delivered", ignoreCase = true))
        assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text))
        assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text))
        assertTrue(text.contains("accepted"))
    }

    @Test
    fun normalizeNoteCollapsesControlsMasksFullPinsAndCapsAtTheWireBound() {
        assertEquals("check in when you can", ShellPanicCommands.normalizeNote(null))
        assertEquals("check in when you can", ShellPanicCommands.normalizeNote("   \n\t  "))
        val masked = ShellPanicCommands.normalizeNote("hello ${hex('A')} world")
        assertFalse(masked.contains(hex('A')))
        assertTrue(masked.contains("<redacted>"))
        val long = ShellPanicCommands.normalizeNote("x".repeat(400))
        assertEquals(PanicCore.MAX_TEXT_CHARS, long.length)
        assertFalse(long.any { it.isISOControl() })
        assertEquals("", ShellPanicCommands.normalizeNote("\u001B\u0007", fallback = ""))
    }

    @Test
    fun resultLinesSayAcceptedAndNeverClaimDelivery() {
        val ok = ShellPanicCommands.resultLines(0)
        assertEquals(2, ok.size)
        assertTrue(ok[0].contains("accepted (200)"))
        assertTrue(ok.joinToString(" ").contains("informational"))
        assertTrue(ok.none { it.contains("delivered", ignoreCase = true) })
        val refused = ShellPanicCommands.resultLines(1)
        assertEquals(1, refused.size)
        assertTrue(refused[0].contains("not accepted"))
        assertFalse(refused[0].contains("refused"))
    }

    @Test
    fun unknownHeadAndVerbRefuseWithFixedBodiesAndNoCall() {
        val seam = Seam()
        val wrongHead = Sinks()
        assertEquals(2, ShellPanicCommands.dispatch(listOf("status"), wrongHead.io(), Theme.PLAIN, seam.call))
        assertEquals(listOf("usage: panic send | banner"), wrongHead.err)
        assertTrue(wrongHead.out.isEmpty())
        assertTrue(seam.calls.isEmpty())

        val wrongSub = Sinks()
        assertEquals(2, ShellPanicCommands.dispatch(listOf("panic", "forward"), wrongSub.io(), Theme.PLAIN, seam.call))
        assertEquals(listOf("usage: panic send | banner"), wrongSub.err)
        assertTrue(seam.calls.isEmpty())
    }

    @Test
    fun sendWithoutTargetOrWithBadOptionRefusesBeforeConsent() {
        val seam = Seam()
        val noTarget = Sinks()
        assertEquals(2, ShellPanicCommands.dispatch(listOf("panic", "send"), noTarget.io(), Theme.PLAIN, seam.call))
        assertEquals(listOf("no panic target"), noTarget.err)
        assertTrue(seam.calls.isEmpty())

        val badOption = Sinks()
        assertEquals(
            2,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2:8443", "--mystery", "x"),
                badOption.io(), Theme.PLAIN, seam.call,
            ),
        )
        assertEquals(listOf("invalid panic option"), badOption.err)
        assertTrue(seam.calls.isEmpty())
    }

    @Test
    fun sendRefusesForwardAttemptsWithoutCallingTheSeam() {
        val seam = Seam()
        val s = Sinks()
        assertEquals(
            2,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2:8443", "--text", "hello", "--forward", "--yes"),
                s.io(), Theme.PLAIN, seam.call,
            ),
        )
        assertEquals(listOf("forwarding is not available"), s.err)
        assertTrue(seam.calls.isEmpty())
        assertFalse(s.joined().contains("hello"))
    }

    @Test
    fun sendRefusesAnUnwiredTlsAnchorWithoutCallingTheSeam() {
        val seam = Seam()
        val s = Sinks()
        assertEquals(
            2,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2:8443", "--host-fp", hex('B'), "--yes"),
                s.io(), Theme.PLAIN, seam.call,
            ),
        )
        assertEquals(listOf("TLS anchor is not available for panic send"), s.err)
        assertTrue(seam.calls.isEmpty())
        assertFalse(s.joined().contains(hex('B')))
    }

    @Test
    fun sendWithoutConsentNeverReachesTheSeamOffTty() {
        val seam = Seam()
        val s = Sinks()
        assertEquals(
            2,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2:8443", "--text", "hello"),
                s.io(), Theme.PLAIN, seam.call,
            ),
        )
        assertTrue(seam.calls.isEmpty())
        assertFalse(s.joined().contains("hello"))
    }

    @Test
    fun sendWithTypedYesOffTtySubmitsCanonicalArgvAndAcceptedWording() {
        val seam = Seam()
        val s = Sinks()
        assertEquals(
            0,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2:8443", "--text", "hello there", "--yes"),
                s.io(), Theme.PLAIN, seam.call,
            ),
        )
        assertEquals(listOf(listOf("panic", "192.168.1.2:8443", "--text", "hello there")), seam.calls)
        assertTrue(s.joined().contains("accepted (200)"))
        assertTrue(s.joined().contains("informational"))
        assertFalse(s.joined().contains("delivered", ignoreCase = true))
        assertFalse(s.joined().contains("panic to"))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun sendNormalizesTheNoteBeforeHandoffAndNeverForwardsConsent() {
        val seam = Seam()
        val s = Sinks()
        val note = "  hi\nthere  "
        assertEquals(
            0,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2", "--text", note, "--yes"),
                s.io(), Theme.PLAIN, seam.call,
            ),
        )
        val argv = seam.calls.single()
        assertEquals(listOf("panic", "192.168.1.2", "--text", "hi there"), argv)
        assertFalse(argv.any { it == "--yes" })
        assertFalse(argv.any { it.startsWith("--host-fp") })
        assertFalse(s.joined().contains("\u001B"))
    }

    @Test
    fun sendMapsSeamRefusalAndExceptionToStatusThreeWithFixedCopy() {
        val refused = Seam(status = 1)
        val s = Sinks()
        assertEquals(
            3,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2", "--yes"),
                s.io(), Theme.PLAIN, refused.call,
            ),
        )
        assertEquals(listOf("alert not accepted (status not reported)"), s.out)
        assertFalse(s.joined().contains("delivered", ignoreCase = true))

        val broken = Seam(failure = IllegalStateException("token=secret"))
        val t = Sinks()
        assertEquals(
            3,
            ShellPanicCommands.dispatch(
                listOf("panic", "send", "192.168.1.2", "--yes"),
                t.io(), Theme.PLAIN, broken.call,
            ),
        )
        assertEquals(listOf("alert not accepted (status not reported)"), t.out)
        assertFalse(t.joined().contains("secret"))
    }

    @Test
    fun bannerFromAnUnknownOriginNeverAttributesAnAliasOrFullPin() {
        val seam = Seam()
        val fp = hex('C')
        val s = Sinks()
        assertEquals(
            0,
            ShellPanicCommands.dispatch(
                listOf("panic", "banner", "--fp", fp, "--note", "check in"),
                s.io(), Theme.PLAIN, seam.call,
            ),
        )
        assertTrue(seam.calls.isEmpty())
        assertTrue(s.joined().contains("unknown origin ${fp.take(12)}"))
        assertTrue(s.joined().contains("from unknown origin"))
        assertFalse(s.joined().contains(fp))
        assertTrue(s.joined().contains("informational only"))
        assertFalse(s.joined().contains("delivered", ignoreCase = true))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun bannerAttributesAnOriginOnlyWhenItIsQrKnown() {
        val origin = hex('D')
        val sender = hex('E')
        val s = Sinks()
        assertEquals(
            0,
            ShellPanicCommands.dispatch(
                listOf(
                    "panic", "banner", "--fp", sender, "--origin", origin,
                    "--note", "help", "--hops", "1", "--known", origin,
                ),
                s.io(), Theme.PLAIN, Seam().call,
            ),
        )
        val text = s.joined()
        assertTrue(text.contains("known origin ${origin.take(12)}"))
        assertTrue(text.contains("relayed by ${sender.take(12)}"))
        assertFalse(text.contains(sender))
        assertFalse(text.contains(origin))
        // The relay and the author are never the same identity.
        assertFalse(text.contains("relayed by ${origin.take(12)}"))
    }

    @Test
    fun bannerNeverUsesTheRelayAsTheAuthorEvenWhenSenderIsKnown() {
        val sender = hex('F')
        val origin = hex('1')
        val s = Sinks()
        ShellPanicCommands.dispatch(
            listOf("panic", "banner", "--fp", sender, "--origin", origin, "--hops", "2", "--known", sender),
            s.io(), Theme.PLAIN, Seam().call,
        )
        val text = s.joined()
        assertTrue(text.contains("from unknown origin ${origin.take(12)}"))
        assertFalse(text.contains("from known origin"))
        assertTrue(text.contains("relayed by ${sender.take(12)}"))
    }

    @Test
    fun bannerRefusesForwardAttemptsAndBadOptionsWithoutRendering() {
        val sender = hex('2')
        val forward = Sinks()
        assertEquals(
            2,
            ShellPanicCommands.dispatch(
                listOf("panic", "banner", "--fp", sender, "--note", "private note", "--forward"),
                forward.io(), Theme.PLAIN, Seam().call,
            ),
        )
        assertEquals(listOf("forwarding is not available"), forward.err)
        assertFalse(forward.joined().contains("private note"))

        val badHops = Sinks()
        assertEquals(
            2,
            ShellPanicCommands.dispatch(
                listOf("panic", "banner", "--fp", sender, "--hops", "99"),
                badHops.io(), Theme.PLAIN, Seam().call,
            ),
        )
        assertEquals(listOf("invalid hop count"), badHops.err)

        val noAlert = Sinks()
        assertEquals(2, ShellPanicCommands.dispatch(listOf("panic", "banner"), noAlert.io(), Theme.PLAIN, Seam().call))
        assertEquals(listOf("no alert identity"), noAlert.err)
    }

    @Test
    fun bannerScrubsNoteControlBytesAndFullPinsFromEverySink() {
        val sender = hex('3')
        val note = "\u001B[31mmeet ${hex('4')} at 10\u0007"
        val s = Sinks()
        assertEquals(
            0,
            ShellPanicCommands.dispatch(
                listOf("panic", "banner", "--fp", sender, "--note", note),
                s.io(), Theme.PLAIN, Seam().call,
            ),
        )
        val text = s.joined()
        assertFalse(text.contains('\u001B'))
        assertFalse(text.contains('\u0007'))
        assertFalse(text.contains(hex('4')))
        assertFalse(text.contains(sender))
        assertTrue(text.contains("<redacted>"))
    }

    @Test
    fun bannerLinesAlwaysCarryExactlyOneHeaderAndOneSafetyLine() {
        val alert = PanicAlert(
            id = "x", senderFp = hex('5'), sentMs = 0L, text = "hi", hops = 1, originFp = hex('6'),
        )
        val lines = ShellPanicCommands.bannerLines(alert, setOf(hex('6')))
        assertEquals(1, lines.count { it.style == PanicBannerStyle.HEADER })
        assertEquals(1, lines.count { it.style == PanicBannerStyle.SAFETY })
        assertEquals(PanicBannerStyle.RELAY, lines.first { it.style == PanicBannerStyle.RELAY }.style)
        assertTrue(lines.none { it.text.any { ch -> ch.isISOControl() } })
    }
}
