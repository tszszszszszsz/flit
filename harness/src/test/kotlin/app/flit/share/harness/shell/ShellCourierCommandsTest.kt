package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure tests for the courier command surface. The one-shot route is an injected
 * fake, so no socket, bag, ledger, file or network is touched. Every output is
 * collected on the plain theme: no ESC byte, version claim, caller token or
 * full 64-hex fingerprint may appear, and no state-changing seam is reached
 * without consent.
 */
class ShellCourierCommandsTest {

    private class Sinks {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val answers = ArrayDeque<String?>()

        fun io(): ReplIo = ReplIo(
            readLine = { answers.removeFirstOrNull() },
            out = { out.add(it) },
            err = { err.add(it) },
        )

        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")
    }

    private class Seam {
        val calls = mutableListOf<List<String>>()
        var result = 0
        var failure: RuntimeException? = null

        fun call(argv: List<String>): Int {
            calls.add(argv)
            failure?.let { throw it }
            return result
        }
    }

    private fun plain() = Theme.PLAIN
    private fun tty() = Theme(colors = false, interactive = true)

    @Test
    fun commandsAreExactlyFiveCarrySpecsWithNoAliases() {
        val specs = ShellCourierCommands.commands()
        assertEquals(
            listOf("drop", "carry", "receive", "status", "sweep"),
            specs.map { it.name },
        )
        assertTrue(specs.all { it.group == "Carry" })
        assertTrue(specs.all { it.available })
        assertTrue(specs.all { it.aliases.isEmpty() })
    }

    @Test
    fun helpLinesCarryNoVersionSloganControlByteOrFullPin() {
        ShellCourierCommands.commands().forEach { spec ->
            assertTrue(spec.helpLine.isNotBlank() && spec.detail.isNotBlank())
            val text = spec.helpLine + spec.detail
            assertFalse(text.any { it.isISOControl() })
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text))
            assertFalse(text.contains("flit://"))
            assertFalse(text.contains(Regex("[0-9A-Fa-f]{64}")))
        }
    }

    @Test
    fun dropBuildsCanonicalArgvAndPrintsBagCopyInstructionOnly() {
        val fp = "A".repeat(64)
        val s = Sinks()
        val seam = Seam()
        val status = ShellCourierCommands.dispatch(
            listOf("courier", "drop", "--to", fp, "--text", "hello", "--bag", "bagdir"),
            s.io(), plain(), seam::call,
        )
        assertEquals(0, status)
        assertEquals(
            listOf("courier", "drop", "--to", fp, "--text", "hello", "--bag", "bagdir"),
            seam.calls.single(),
        )
        assertTrue(s.joined().contains("bag copy is an operator step"))
        assertFalse(s.joined().contains(fp))
        assertFalse(s.joined().contains("hello"))
        assertFalse(s.joined().contains("bagdir"))
        assertFalse(s.all().any { it.contains('\u001B') })
    }

    @Test
    fun carryAcceptsBareVerbAndEqualsFlagsWithoutMovingAnyBagFile() {
        val s = Sinks()
        val seam = Seam()
        val status = ShellCourierCommands.dispatch(
            listOf("carry", "--bag=DIR"), s.io(), plain(), seam::call,
        )
        assertEquals(0, status)
        assertEquals(listOf("courier", "carry", "--bag", "DIR"), seam.calls.single())
        assertTrue(s.joined().contains("bag copy is an operator step"))
        assertFalse(s.joined().contains("DIR"))
        assertFalse(s.all().any { it.contains('\u001B') })
    }

    @Test
    fun statusIsReadOnlyAndNeedsNoConsent() {
        val s = Sinks()
        val seam = Seam()
        val status = ShellCourierCommands.dispatch(
            listOf("courier", "status", "--bag", "bagdir"), s.io(), plain(), seam::call,
        )
        assertEquals(0, status)
        assertEquals(listOf("courier", "status", "--bag", "bagdir"), seam.calls.single())
        assertTrue(s.joined().contains("courier command finished"))
        assertFalse(s.joined().contains("bag copy is an operator step"))
        assertEquals(0, s.answers.size)
    }

    @Test
    fun receiveNeedsTypedYesOffTtyBeforeTheSeam() {
        val declined = Sinks()
        val noSeam = Seam()
        assertEquals(2, ShellCourierCommands.dispatch(
            listOf("courier", "receive", "--bag", "bagdir"), declined.io(), plain(), noSeam::call,
        ))
        assertTrue(declined.joined().contains("confirmation required; nothing received"))
        assertTrue(noSeam.calls.isEmpty())
        assertEquals(0, declined.answers.size)

        val accepted = Sinks()
        val seam = Seam()
        assertEquals(0, ShellCourierCommands.dispatch(
            listOf("courier", "receive", "--yes", "--bag", "bagdir"),
            accepted.io(), plain(), seam::call,
        ))
        assertEquals(listOf("courier", "receive", "--bag", "bagdir"), seam.calls.single())
        assertFalse(accepted.joined().contains("--yes"))
        assertFalse(accepted.joined().contains("bagdir"))
    }

    @Test
    fun sweepIsDestructiveAndNeverAcceptsTypedYesOffTty() {
        val fp = "E".repeat(64)
        val declined = Sinks()
        val noSeam = Seam()
        assertEquals(2, ShellCourierCommands.dispatch(
            listOf("sweep", "--bag", fp), declined.io(), plain(), noSeam::call,
        ))
        assertTrue(declined.joined().contains("interactive confirmation required; nothing swept"))
        assertTrue(noSeam.calls.isEmpty())
        assertEquals(0, declined.answers.size)

        // A typed --yes is EXCHANGE-tier consent only. Sweep deletes parcels,
        // so the same pipe must be refused without reaching the seam.
        val typedYes = Sinks()
        val yesSeam = Seam()
        assertEquals(2, ShellCourierCommands.dispatch(
            listOf("sweep", "--yes", "--bag", fp), typedYes.io(), plain(), yesSeam::call,
        ))
        assertTrue(yesSeam.calls.isEmpty())
        assertTrue(typedYes.joined().contains("interactive confirmation required; nothing swept"))
        assertFalse(typedYes.joined().contains("--yes"))
        assertFalse(typedYes.joined().contains(fp))
        assertFalse(typedYes.all().any { it.contains('\u001B') })
        assertEquals(0, typedYes.answers.size)
    }

    @Test
    fun ttyConsentAcceptsOnlyAffirmativeAnswersAndNeverEchoesThem() {
        for (accepted in listOf("y", "YES", " yes ")) {
            val s = Sinks()
            s.answers.add(accepted)
            val seam = Seam()
            assertEquals(0, ShellCourierCommands.dispatch(
                listOf("receive"), s.io(), tty(), seam::call,
            ))
            assertEquals(1, seam.calls.size)
            // The answer itself is never written back, even when it is "y".
            assertFalse(s.all().any { it == accepted.trim() })
            assertFalse(s.all().any { it.contains('\u001B') })
        }
        for (rejected in listOf("no", "maybe", null)) {
            val s = Sinks()
            s.answers.add(rejected)
            val seam = Seam()
            assertEquals(2, ShellCourierCommands.dispatch(
                listOf("sweep"), s.io(), tty(), seam::call,
            ))
            assertTrue(s.joined().contains("cancelled; nothing swept"))
            assertTrue(seam.calls.isEmpty())
        }
    }

    @Test
    fun typedYesDoesNotBypassAnInteractivePrompt() {
        val s = Sinks()
        val seam = Seam()
        // A TTY must answer for itself; --yes only counts on a pipe.
        assertEquals(2, ShellCourierCommands.dispatch(
            listOf("receive", "--yes"), s.io(), tty(), seam::call,
        ))
        assertTrue(s.joined().contains("open parcels addressed to this identity?"))
        assertTrue(seam.calls.isEmpty())
    }

    @Test
    fun unsupportedAndUnknownVerbsAreFixedRefusalsWithoutCallingTheSeam() {
        val canary = "CANARY-DO-NOT-ECHO"
        val verbs = listOf("handoff", "postParcel", "ack", "copy", "rekey", canary, "")
        verbs.forEach { verb ->
            val s = Sinks()
            val seam = Seam()
            val status = ShellCourierCommands.dispatch(
                listOf("courier", verb, "--to", canary), s.io(), plain(), seam::call,
            )
            assertEquals(2, status)
            assertTrue(seam.calls.isEmpty())
            assertFalse(s.joined().contains(canary))
            assertTrue(s.all().isNotEmpty())
            assertFalse(s.all().any { it.contains('\u001B') })
        }
        val missing = Sinks()
        val noSeam = Seam()
        assertEquals(2, ShellCourierCommands.dispatch(listOf("courier"), missing.io(), plain(), noSeam::call))
        assertEquals(2, ShellCourierCommands.dispatch(emptyList(), missing.io(), plain(), noSeam::call))
        assertTrue(noSeam.calls.isEmpty())
    }

    @Test
    fun malformedOptionsAndValuesRefuseBeforeTheSeam() {
        val fp = "B".repeat(64)
        val cases = listOf(
            listOf("courier", "drop", "--to"),                              // missing value
            listOf("courier", "drop", "--to", fp),                           // no note or file
            listOf("courier", "drop", "--to", fp, "--text", "x", "--file", "y"),
            listOf("courier", "carry", "stray"),                             // stray positional
            listOf("courier", "carry", "--bag", "a\u001B"),                  // control byte
            listOf("courier", "carry", "--bag", ""),                         // blank value
            listOf("courier", "carry", "--bag", "x".repeat(4097)),           // too long
            listOf("courier", "receive", "--bag", "x", "--yes", "extra"),   // stray positional
        )
        cases.forEach { tokens ->
            val s = Sinks()
            val seam = Seam()
            assertEquals(2, ShellCourierCommands.dispatch(tokens, s.io(), plain(), seam::call))
            assertTrue(seam.calls.isEmpty(), "seam reached for $tokens")
            assertTrue(s.all().isNotEmpty())
            assertFalse(s.all().any { it.contains('\u001B') })
            assertFalse(s.joined().contains(fp))
        }
    }

    @Test
    fun seamFailureUsesFixedBodyAndDoesNotRelayFailureText() {
        val canary = "CANARY-FAILURE-TEXT-flit://t=CANARY"
        val s = Sinks()
        val seam = Seam().apply { failure = RuntimeException(canary) }
        assertEquals(1, ShellCourierCommands.dispatch(
            listOf("drop", "--to", "C".repeat(64), "--text", "note"),
            s.io(), plain(), seam::call,
        ))
        assertEquals(1, seam.calls.size)
        assertTrue(s.joined().contains("courier command failed"))
        assertFalse(s.joined().contains("CANARY"))
        assertFalse(s.joined().contains("flit://"))
    }

    @Test
    fun nonZeroSeamStatusPropagatesWithoutASuccessBody() {
        val s = Sinks()
        val seam = Seam().apply { result = 3 }
        assertEquals(3, ShellCourierCommands.dispatch(
            listOf("courier", "receive", "--yes"), s.io(), plain(), seam::call,
        ))
        assertTrue(s.joined().contains("courier command failed"))
        assertFalse(s.joined().contains("courier command finished"))
    }

    @Test
    fun everyCourierPathIsFreeOfSecretVersionFullPinAndEscapeUnderPlain() {
        val fp = "D".repeat(64)
        val ticket = "flit://get?t=CANARY-TOKEN&p=" + fp
        val versionLike = "v2.9.4-beta"
        val allOutput = ArrayList<String>()
        val seam = Seam()
        val paths = listOf(
            listOf("courier", "drop", "--to", fp, "--text", versionLike),
            listOf("courier", "carry", "--cert", ticket),
            listOf("courier", "receive"),
            listOf("courier", "status", "--bag", "bagdir"),
            listOf("courier", "sweep"),
            listOf("courier", "handoff", "--to", fp),
            listOf("courier", "drop", "--to", "--text"),
        )
        paths.forEach { tokens ->
            val s = Sinks()
            ShellCourierCommands.dispatch(tokens, s.io(), plain(), seam::call)
            allOutput.addAll(s.all())
        }
        assertTrue(allOutput.isNotEmpty())
        assertTrue(allOutput.none { it.contains('\u001B') })
        assertFalse(allOutput.any { it.contains(fp) })
        assertFalse(allOutput.any { it.contains(versionLike) })
        assertFalse(allOutput.any { it.contains("CANARY") })
        assertFalse(allOutput.any { it.contains("flit://") })
    }
}
