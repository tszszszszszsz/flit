package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pure tests for the trust/gate/pair surface. The only network-adjacent seam is
 * an in-memory recorder: no socket, file, environment or console is touched.
 * Every sink is captured so a secret, a full pin or an ESC byte would be
 * visible to a leak assertion.
 */
class ShellTrustCommandsTest {

    private class Sinks(private val answers: List<String> = emptyList()) {
        private val queue = answers.toMutableList()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val hiddenLabels = mutableListOf<String>()
        var hiddenReads = 0

        private fun next(): String? = if (queue.isEmpty()) null else queue.removeAt(0)

        fun io(): ReplIo = ReplIo(
            readLine = { next() },
            readSecret = { label ->
                hiddenReads++
                hiddenLabels.add(label)
                next()?.toCharArray()
            },
            out = { out.add(it) },
            err = { err.add(it) },
        )

        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")
    }

    private class Caller(private val result: Int = 0, private val throwFailure: Boolean = false) {
        var calls = 0
        var argv: List<String>? = null
        val call: (List<String>) -> Int = { args ->
            calls++
            argv = args
            if (throwFailure) throw IllegalStateException("token-in-message") else result
        }
    }

    /** Trust writes are PRIVILEGED: one affirmative TTY answer, never a typed --yes. */
    private fun privilegedWrite(
        session: Session,
        verb: String,
        kind: String,
        fp: String,
    ): Int {
        val sinks = Sinks(listOf("yes"))
        return ShellTrustCommands.dispatch(
            listOf("trust", verb, kind, fp),
            sinks.io(), Theme(colors = false, interactive = true), session,
        ) { 0 }
    }

    private companion object {
        const val FP_A = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        const val FP_B = "FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210"
        const val INVITE = "invite-7-secret"
        const val CIRCLE = "circle-7"
        const val HOST = "192.168.1.12:8443"

        fun assertClean(text: String, vararg secrets: String) {
            assertFalse(text.any { it == '\u001B' }, "ESC byte in output")
            assertFalse(text.any { it.isISOControl() && it != '\n' && it != '\t' }, "control byte in output")
            assertNoLeak(text, *secrets)
        }

        fun assertNoLeak(text: String, vararg secrets: String) {
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text), "version-like claim in output")
            assertFalse(text.contains(Regex("[0-9A-Fa-f]{64,}")), "full pin in output")
            for (secret in secrets) {
                if (secret.length >= 4) assertFalse(text.contains(secret), "secret in output")
            }
        }
    }

    @Test
    fun commandsAreExactlyGatesTrustPairWithNoAliasesOrUnsafeHelpText() {
        val specs = ShellTrustCommands.commands()
        assertEquals(listOf("gates", "trust", "pair"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Operator" })
        assertTrue(specs.all { it.available })
        assertTrue(specs.all { it.aliases.isEmpty() })
        specs.forEach { spec ->
            val text = spec.helpLine + spec.detail
            assertTrue(text.isNotBlank())
            assertClean(text)
            assertFalse(text.contains("flit://"))
        }
        assertTrue(specs.first { it.name == "gates" }.detail.contains("off by default"))
        assertTrue(specs.first { it.name == "pair" }.detail.contains("hidden", ignoreCase = true))
    }

    @Test
    fun defaultDisplayShowsBothGatesOffWithEmptyRostersAndRecordsTheBoundary() {
        val s = Sinks()
        val status = ShellTrustCommands.dispatch(listOf("gates"), s.io(), Theme.PLAIN, Session()) { 0 }
        assertEquals(0, status)
        assertTrue(s.joined().contains("onlyTrusted=off qrOnly=off"))
        assertTrue(s.joined().contains("pinned=0 known=0"))
        assertTrue(s.joined().contains("host prepare gates remain off"))
        assertClean(s.joined())
    }

    @Test
    fun enablingAnyGateWithAnEmptyRosterIsRefusedWithoutChangingTheDisplay() {
        for (target in listOf("only-trusted", "qr-only", "both")) {
            val session = Session()
            val s = Sinks()
            val status = ShellTrustCommands.dispatch(
                listOf("gates", "on", target), s.io(), Theme.PLAIN, session,
            ) { 0 }
            assertEquals(2, status)
            assertTrue(s.err.joinToString("\n").contains("roster is empty"))
            val shown = Sinks()
            ShellTrustCommands.dispatch(listOf("gates"), shown.io(), Theme.PLAIN, session) { 0 }
            assertTrue(shown.joined().contains("onlyTrusted=off qrOnly=off"))
            assertClean(s.joined())
        }
    }

    @Test
    fun rosterWriteNeedsExplicitConsentAndNeverEchoesTheFingerprint() {
        val session = Session()
        val declined = Sinks()
        assertEquals(
            2,
            ShellTrustCommands.dispatch(
                listOf("trust", "add", "pinned", FP_A), declined.io(), Theme.PLAIN, session,
            ) { 0 },
        )
        val afterDecline = Sinks()
        ShellTrustCommands.dispatch(listOf("trust", "list"), afterDecline.io(), Theme.PLAIN, session) { 0 }
        assertTrue(afterDecline.joined().contains("pinned=0"))

        val added = Sinks(listOf("yes"))
        assertEquals(
            0,
            ShellTrustCommands.dispatch(
                listOf("trust", "add", "pinned", FP_A),
                added.io(), Theme(colors = false, interactive = true), session,
            ) { 0 },
        )
        assertClean(added.joined(), FP_A)

        val list = Sinks()
        assertEquals(0, ShellTrustCommands.dispatch(listOf("trust", "list"), list.io(), Theme.PLAIN, session) { 0 })
        assertTrue(list.joined().contains("pinned=1"))
        assertTrue(list.joined().contains(FP_A.take(12)))
        assertFalse(list.joined().contains(FP_A), "full pin shown by trust list")
        assertClean(list.joined(), FP_A)
    }

    @Test
    fun typedYesOffTtyCannotWriteThePinnedRoster() {
        val session = Session()
        val s = Sinks()
        val status = ShellTrustCommands.dispatch(
            listOf("trust", "add", "pinned", FP_A, "--yes"), s.io(), Theme.PLAIN, session,
        ) { 0 }
        assertEquals(2, status)
        assertTrue(s.joined().contains("tty required"))
        val list = Sinks()
        ShellTrustCommands.dispatch(listOf("trust", "list"), list.io(), Theme.PLAIN, session) { 0 }
        assertTrue(list.joined().contains("pinned=0"))
        assertClean(s.joined(), FP_A)
    }

    @Test
    fun ttyConsentDeclineLeavesTheRosterUnchanged() {
        val session = Session()
        val tty = Theme(colors = false, interactive = true)
        val s = Sinks(listOf("n"))
        assertEquals(
            2,
            ShellTrustCommands.dispatch(
                listOf("trust", "add", "known", FP_A), s.io(), tty, session,
            ) { 0 },
        )
        val list = Sinks()
        ShellTrustCommands.dispatch(listOf("trust", "list"), list.io(), Theme.PLAIN, session) { 0 }
        assertTrue(list.joined().contains("known=0"))
    }

    @Test
    fun onlyTrustedCanBeEnabledAfterAPinnedRosterIsPopulated() {
        val session = Session()
        privilegedWrite(session, "add", "pinned", FP_A)
        val s = Sinks()
        assertEquals(
            0,
            ShellTrustCommands.dispatch(listOf("gates", "on", "only-trusted"), s.io(), Theme.PLAIN, session) { 0 },
        )
        assertTrue(s.joined().contains("onlyTrusted=on qrOnly=off"))
        assertClean(s.joined(), FP_A)
    }

    @Test
    fun bothGatesRequireTheSameFingerprintInBothRosters() {
        val session = Session()
        privilegedWrite(session, "add", "pinned", FP_A)
        privilegedWrite(session, "add", "known", FP_B)

        val different = Sinks()
        assertEquals(
            2,
            ShellTrustCommands.dispatch(listOf("gates", "on", "both"), different.io(), Theme.PLAIN, session) { 0 },
        )
        assertTrue(different.joined().contains("no shared fingerprint"))

        privilegedWrite(session, "add", "known", FP_A)
        val same = Sinks()
        assertEquals(
            0,
            ShellTrustCommands.dispatch(listOf("gates", "on", "both"), same.io(), Theme.PLAIN, session) { 0 },
        )
        assertTrue(same.joined().contains("onlyTrusted=on qrOnly=on"))
        assertClean(same.joined(), FP_A, FP_B)
    }

    @Test
    fun gatesOffClearsBothSettingsWithoutTouchingRosters() {
        val session = Session()
        privilegedWrite(session, "add", "pinned", FP_A)
        ShellTrustCommands.dispatch(listOf("gates", "on", "only-trusted"), Sinks().io(), Theme.PLAIN, session) { 0 }
        val s = Sinks()
        assertEquals(0, ShellTrustCommands.dispatch(listOf("gates", "off"), s.io(), Theme.PLAIN, session) { 0 })
        assertTrue(s.joined().contains("onlyTrusted=off qrOnly=off"))
        val list = Sinks()
        ShellTrustCommands.dispatch(listOf("trust", "list"), list.io(), Theme.PLAIN, session) { 0 }
        assertTrue(list.joined().contains("pinned=1"))
    }

    @Test
    fun rosterRemoveNeedsConsentAndDoesNotEnableOrDisableAGate() {
        val session = Session()
        privilegedWrite(session, "add", "pinned", FP_A)
        ShellTrustCommands.dispatch(listOf("gates", "on", "only-trusted"), Sinks().io(), Theme.PLAIN, session) { 0 }
        assertEquals(
            2,
            ShellTrustCommands.dispatch(
                listOf("trust", "remove", "pinned", FP_A), Sinks().io(), Theme.PLAIN, session,
            ) { 0 },
        )
        assertEquals(0, privilegedWrite(session, "remove", "pinned", FP_A))
        val shown = Sinks()
        ShellTrustCommands.dispatch(listOf("gates"), shown.io(), Theme.PLAIN, session) { 0 }
        assertTrue(shown.joined().contains("onlyTrusted=on"))
        val list = Sinks()
        ShellTrustCommands.dispatch(listOf("trust", "list"), list.io(), Theme.PLAIN, session) { 0 }
        assertTrue(list.joined().contains("pinned=0"))
    }

    @Test
    fun malformedFingerprintsAreRefusedWithoutEchoingTheInput() {
        val session = Session()
        for (bad in listOf(FP_A.dropLast(1), FP_A + "G", "flit://get?t=$INVITE", "\u001B$FP_A")) {
            val s = Sinks()
            val status = ShellTrustCommands.dispatch(
                listOf("trust", "add", "pinned", bad, "--yes"), s.io(), Theme.PLAIN, session,
            ) { 0 }
            assertEquals(2, status)
            assertTrue(s.joined().contains("invalid fingerprint"))
            assertFalse(s.joined().contains(bad.take(20)))
            assertClean(s.joined(), bad)
        }
        val list = Sinks()
        ShellTrustCommands.dispatch(listOf("trust", "list"), list.io(), Theme.PLAIN, session) { 0 }
        assertTrue(list.joined().contains("pinned=0"))
    }

    @Test
    fun pairWithFlagsAndYesBuildsAnAllowlistedCircleJoinArgv() {
        val caller = Caller(result = 0)
        val s = Sinks()
        val status = ShellTrustCommands.dispatch(
            listOf(
                "pair", CIRCLE, "--invite", INVITE, "--host-fp", FP_A,
                "--host", HOST, "--yes",
            ),
            s.io(), Theme.PLAIN, Session(), caller.call,
        )
        assertEquals(0, status)
        assertEquals(1, caller.calls)
        assertEquals(
            listOf("circle", "join", "--circle", CIRCLE, "--invite", INVITE, "--host-fp", FP_A, "--host", HOST),
            caller.argv,
        )
        val argv = caller.argv!!
        assertFalse(argv.contains("host"))
        assertFalse(argv.any { it.startsWith("--only-trusted") || it.startsWith("--qr-only") })
        assertEquals(0, s.hiddenReads)
        assertClean(s.joined(), INVITE, FP_A)
    }

    @Test
    fun pairUnderATtyUsesHiddenInputForInviteAndPinThenAsksConsent() {
        val caller = Caller()
        val tty = Theme(colors = false, interactive = true)
        // Hidden answers are consumed first, then the TTY consent answer.
        val s = Sinks(listOf(INVITE, FP_B, "yes"))
        val status = ShellTrustCommands.dispatch(
            listOf("pair", CIRCLE, "--host", HOST), s.io(), tty, Session(), caller.call,
        )
        assertEquals(0, status)
        assertEquals(2, s.hiddenReads)
        assertEquals(listOf("invite", "TLS anchor"), s.hiddenLabels)
        assertEquals(1, caller.calls)
        assertEquals(INVITE, caller.argv!![caller.argv!!.indexOf("--invite") + 1])
        assertEquals(FP_B, caller.argv!![caller.argv!!.indexOf("--host-fp") + 1])
        assertClean(s.joined(), INVITE, FP_B)
    }

    @Test
    fun interactivePairFailsClosedWithoutAHiddenInputSink() {
        val caller = Caller()
        val tty = Theme(colors = false, interactive = true)
        val io = ReplIo(readLine = { "yes" }, readSecret = null, out = {}, err = {})
        val status = ShellTrustCommands.dispatch(
            listOf("pair", CIRCLE), io, tty, Session(), caller.call,
        )
        assertEquals(2, status)
        assertEquals(0, caller.calls)
    }

    @Test
    fun pairNeedsTypedYesWhenTheOutputIsPiped() {
        val caller = Caller()
        val s = Sinks(listOf(INVITE, FP_A))
        val status = ShellTrustCommands.dispatch(
            listOf("pair", CIRCLE), s.io(), Theme.PLAIN, Session(), caller.call,
        )
        assertEquals(2, status)
        assertEquals(0, caller.calls)
        assertTrue(s.joined().contains("confirmation required"))
        assertClean(s.joined(), INVITE, FP_A)
    }

    @Test
    fun pairRefusesGateFlagsAndNeverInjectsThemIntoTheSeam() {
        for (flag in listOf("--only-trusted", "--qr-only", "--pinned", "--known")) {
            val caller = Caller()
            val s = Sinks()
            val status = ShellTrustCommands.dispatch(
                listOf(
                    "pair", CIRCLE, flag, FP_A, "--invite", INVITE,
                    "--host-fp", FP_B, "--yes",
                ),
                s.io(), Theme.PLAIN, Session(), caller.call,
            )
            assertEquals(2, status)
            assertEquals(0, caller.calls)
            assertTrue(s.joined().contains("invalid trust option"))
            assertClean(s.joined(), INVITE, FP_A, FP_B)
        }
    }

    @Test
    fun pairRefusesBadCircleHostInviteAndAnchorWithoutCallingTheSeam() {
        val cases = listOf(
            listOf("-bad", "--invite", INVITE, "--host-fp", FP_A, "--yes"),
            listOf(CIRCLE, "--host", "host with space", "--invite", INVITE, "--host-fp", FP_A, "--yes"),
            listOf(CIRCLE, "--invite", "bad invite", "--host-fp", FP_A, "--yes"),
            listOf(CIRCLE, "--invite", INVITE, "--host-fp", FP_A.dropLast(2), "--yes"),
        )
        for (args in cases) {
            val caller = Caller()
            val s = Sinks()
            val status = ShellTrustCommands.dispatch(
                listOf("pair") + args, s.io(), Theme.PLAIN, Session(), caller.call,
            )
            assertEquals(2, status)
            assertEquals(0, caller.calls)
            assertClean(s.joined(), INVITE, FP_A)
        }
    }

    @Test
    fun pairSeamFailureIsReportedWithAFixedBody() {
        val caller = Caller(throwFailure = true)
        val s = Sinks()
        val status = ShellTrustCommands.dispatch(
            listOf("pair", CIRCLE, "--invite", INVITE, "--host-fp", FP_A, "--yes"),
            s.io(), Theme.PLAIN, Session(), caller.call,
        )
        assertEquals(1, status)
        assertTrue(s.joined().contains("pair failed"))
        assertFalse(s.joined().contains("token-in-message"))
        assertClean(s.joined(), INVITE, FP_A)
    }

    @Test
    fun pairAndRosterWritesNeverEnableAGate() {
        val session = Session()
        val caller = Caller()
        privilegedWrite(session, "add", "pinned", FP_A)
        ShellTrustCommands.dispatch(
            listOf("pair", CIRCLE, "--invite", INVITE, "--host-fp", FP_A, "--yes"),
            Sinks().io(), Theme.PLAIN, session, caller.call,
        )
        val s = Sinks()
        ShellTrustCommands.dispatch(listOf("gates"), s.io(), Theme.PLAIN, session) { 0 }
        assertTrue(s.joined().contains("onlyTrusted=off qrOnly=off"))
        assertClean(s.joined(), INVITE, FP_A)
    }

    @Test
    fun gateStateIsIsolatedPerSession() {
        val first = Session()
        val second = Session()
        privilegedWrite(first, "add", "pinned", FP_A)
        ShellTrustCommands.dispatch(listOf("gates", "on", "only-trusted"), Sinks().io(), Theme.PLAIN, first) { 0 }

        val other = Sinks()
        ShellTrustCommands.dispatch(listOf("gates"), other.io(), Theme.PLAIN, second) { 0 }
        assertTrue(other.joined().contains("onlyTrusted=off qrOnly=off"))
        assertTrue(other.joined().contains("pinned=0"))
    }

    @Test
    fun unknownCommandsAndOptionsUseFixedRefusalsAndDoNotEchoTheCallerToken() {
        val hostile = "flit://get?t=$INVITE"
        val caller = Caller()
        for (tokens in listOf(listOf(hostile), listOf("gates", hostile), listOf("trust", hostile))) {
            val s = Sinks()
            val status = ShellTrustCommands.dispatch(tokens, s.io(), Theme.PLAIN, Session(), caller.call)
            assertEquals(2, status)
            assertFalse(s.joined().contains(INVITE))
            assertClean(s.joined(), hostile)
        }
        assertEquals(0, caller.calls)
    }

    @Test
    fun gatesAcceptFlagTargetsWithoutInjectingAnythingIntoAHostArgv() {
        val session = Session()
        val empty = Sinks()
        assertEquals(
            2,
            ShellTrustCommands.dispatch(listOf("gates", "on", "--only-trusted"), empty.io(), Theme.PLAIN, session) { 0 },
        )
        privilegedWrite(session, "add", "pinned", FP_A)
        val on = Sinks()
        assertEquals(
            0,
            ShellTrustCommands.dispatch(listOf("gates", "on", "--only-trusted"), on.io(), Theme.PLAIN, session) { 0 },
        )
        assertTrue(on.joined().contains("onlyTrusted=on qrOnly=off"))
        val off = Sinks()
        assertEquals(
            0,
            ShellTrustCommands.dispatch(listOf("gates", "off", "--both"), off.io(), Theme.PLAIN, session) { 0 },
        )
        assertTrue(off.joined().contains("onlyTrusted=off qrOnly=off"))
        assertClean(on.joined() + off.joined(), FP_A)
    }

    @Test
    fun pairAcceptsAFaggedCircleIdAndStillBuildsOnlyCircleJoinArgv() {
        val caller = Caller()
        val s = Sinks()
        val status = ShellTrustCommands.dispatch(
            listOf("pair", "--circle", CIRCLE, "--invite", INVITE, "--host-fp", FP_A, "--yes"),
            s.io(), Theme.PLAIN, Session(), caller.call,
        )
        assertEquals(0, status)
        assertEquals(
            listOf("circle", "join", "--circle", CIRCLE, "--invite", INVITE, "--host-fp", FP_A),
            caller.argv,
        )
        assertClean(s.joined(), INVITE, FP_A)
    }

    @Test
    fun fullFlowUnderAColorThemeStillEmitsNoEscOrVersion() {
        val caller = Caller()
        val theme = Theme(colors = true, interactive = true)
        val captured = mutableListOf<String>()
        val io = ReplIo(
            readLine = { "yes" },
            readSecret = { _ -> INVITE.toCharArray() },
            out = { captured.add(it) },
            err = { captured.add(it) },
        )
        val session = Session()
        ShellTrustCommands.dispatch(listOf("gates"), io, theme, session, caller.call)
        ShellTrustCommands.dispatch(listOf("trust", "add", "pinned", FP_A), io, theme, session, caller.call)
        ShellTrustCommands.dispatch(listOf("gates", "on", "only-trusted"), io, theme, session, caller.call)
        ShellTrustCommands.dispatch(listOf("trust", "list"), io, theme, session, caller.call)
        ShellTrustCommands.dispatch(
            listOf("pair", CIRCLE, "--invite", INVITE, "--host-fp", FP_B, "--yes"),
            io, theme, session, caller.call,
        )
        val text = captured.joinToString("\n")
        assertNotNull(caller.argv)
        // Colour mode legitimately emits SGR bytes; the secrecy and no-version
        // guarantees must still hold before styling is applied.
        assertTrue(captured.any { it.contains('\u001B') })
        assertNoLeak(text, INVITE, FP_A, FP_B)
        assertFalse(text.contains(FP_A))
        assertFalse(text.contains(FP_B))
    }
}
