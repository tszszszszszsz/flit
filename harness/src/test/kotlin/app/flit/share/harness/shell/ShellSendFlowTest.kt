package app.flit.share.harness.shell

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure tests for the transfer command surface. The only network-adjacent seam
 * is an injected recorder; no file is opened, no socket touched and no listener
 * started. Every flow runs under [Theme.PLAIN] unless a case explicitly needs a
 * TTY answer, and every sink is captured in memory so no secret can escape a
 * test unnoticed.
 */
class ShellSendFlowTest {

    private class Sinks(
        answers: List<String> = emptyList(),
    ) {
        private val queue = answers.toMutableList()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var hiddenReads = 0

        fun next(): String? = if (queue.isEmpty()) null else queue.removeAt(0)

        fun io(): ReplIo = ReplIo(
            readLine = { next() },
            readSecret = { _ ->
                hiddenReads++
                next()?.toCharArray()
            },
            out = { out.add(it) },
            err = { err.add(it) },
        )

        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")
    }

    private class Recorder(var result: Int = 0) {
        var calls = 0
        var target: String? = null
        var files: List<String> = emptyList()
        var offerCode: String? = null
        var pin: String? = null

        val send: (String, List<String>, String?, String?) -> Int = { t, f, o, p ->
            calls++
            target = t
            files = f
            offerCode = o
            pin = p
            result
        }
    }

    private companion object {
        const val TARGET = "192.168.1.12:8443"
        const val OFFER = "OFFER-7"
        const val FILE_A = "/tmp/a.txt"
        const val FILE_B = "/tmp/b.txt"

        const val ANCHOR =
            "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        const val OTHER_ANCHOR =
            "FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210"
    }

    @Test
    fun commandsAreExactlySendAndServeWithTheTransferGroupAndNoAliases() {
        val specs = ShellSendFlow.commands()
        assertEquals(listOf("send", "serve"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Transfer" })
        assertTrue(specs.all { it.available })
        assertTrue(specs.all { it.aliases.isEmpty() })

        val send = specs.first { it.name == "send" }
        val text = send.helpLine + send.detail
        assertTrue(text.contains("offerCode"))
        assertTrue(text.contains("--pin"))
        assertTrue(text.contains("TLS anchor"))
        assertTrue(text.contains("--host-fp"))
        assertTrue(text.contains("consent", ignoreCase = true))

        val serve = specs.first { it.name == "serve" }
        assertTrue(serve.detail.contains("bounded"))
        assertTrue(serve.detail.contains("auto-accept"))
    }

    @Test
    fun helpCarriesNoVersionSloganControlByteUriOrFullPin() {
        ShellSendFlow.commands().forEach { spec ->
            val text = spec.helpLine + spec.detail
            assertTrue(text.isNotBlank())
            assertFalse(text.any { it.isISOControl() })
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text))
            assertFalse(text.contains("pairing code", ignoreCase = true))
            assertFalse(text.contains("verification", ignoreCase = true))
            assertFalse(text.contains("flit://"))
            assertFalse(text.contains(Regex("[0-9A-Fa-f]{64}")))
        }
    }

    @Test
    fun sendWithFlagsAndYesCallsTheInjectedSeamExactlyOnceWithoutEchoingSecrets() = runBlocking {
        val recorder = Recorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf(
                "send", TARGET, FILE_A, FILE_B,
                "--pin", OFFER, "--host-fp", ANCHOR, "--yes",
            ),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(0, status)
        assertEquals(1, recorder.calls)
        assertEquals(TARGET, recorder.target)
        assertEquals(listOf(FILE_A, FILE_B), recorder.files)
        assertEquals(OFFER, recorder.offerCode)
        assertEquals(ANCHOR, recorder.pin)
        assertTrue(s.joined().contains("send finished"))
        assertFalse(s.joined().contains(OFFER))
        assertFalse(s.joined().contains(ANCHOR))
        assertFalse(s.joined().contains("flit://"))
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun equalsFormFlagsAreAcceptedAndMappedToTheSameArguments() = runBlocking {
        val recorder = Recorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--pin=$OFFER", "--host-fp=$ANCHOR", "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(0, status)
        assertEquals(OFFER, recorder.offerCode)
        assertEquals(ANCHOR, recorder.pin)
        assertFalse(s.joined().contains(OFFER))
        assertFalse(s.joined().contains(ANCHOR))
    }

    @Test
    fun sendInNonTtyWithoutYesRefusesAndNeverSends() = runBlocking {
        val recorder = Recorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(2, status)
        assertEquals(0, recorder.calls)
        assertTrue(s.joined().contains("confirmation required"))
        assertTrue(s.all().isNotEmpty())
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun sendInTtyRequiresAnAffirmativeAnswer() = runBlocking {
        val interactive = Theme(colors = false, interactive = true)

        // Optional offerCode and anchor prompts come before the consent answer.
        val yes = Recorder()
        val yesSinks = Sinks(listOf("", "", "  YES  "))
        assertEquals(0, ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A),
            yesSinks.io(), interactive, Session(), yes.send,
        ))
        assertEquals(1, yes.calls)
        assertTrue(yesSinks.joined().contains("[y/N]"))

        val no = Recorder()
        val noSinks = Sinks(listOf("", "", "n"))
        assertEquals(2, ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A),
            noSinks.io(), interactive, Session(), no.send,
        ))
        assertEquals(0, no.calls)
        assertTrue(noSinks.joined().contains("nothing sent"))

        val eof = Recorder()
        val eofSinks = Sinks(listOf("", "", ""))
        assertEquals(2, ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A),
            eofSinks.io(), interactive, Session(), eof.send,
        ))
        assertEquals(0, eof.calls)
    }

    @Test
    fun hiddenPromptsFailClosedOnATtyWithoutAHiddenInputSeam() = runBlocking {
        // A TTY echoes io.readLine(); with no readSecret the offerCode/TLS anchor
        // must never be collected that way. The flow cancels before any prompt,
        // any echoing read, or any call to the injected seam.
        val recorder = Recorder()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var lineReads = 0
        val io = ReplIo(
            readLine = { lineReads++; "CANARY-SHOULD-NOT-BE-READ" },
            readSecret = null,
            out = { out.add(it) },
            err = { err.add(it) },
        )
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A),
            io, Theme(colors = false, interactive = true), Session(), recorder.send,
        )
        assertEquals(2, status)
        assertEquals(0, recorder.calls)
        assertEquals(0, lineReads)
        assertTrue((out + err).any { it.contains("hidden input unavailable") })
        assertFalse((out + err).any { it.contains("CANARY") })
        assertTrue((out + err).none { it.contains('\u001B') })
    }

    @Test
    fun flagDrivenSendStillWorksOnATtyWithoutAHiddenInputSeam() = runBlocking {
        // Both hidden values arrive as flags, so no hidden prompt is needed:
        // the fail-closed guard must not block a consented flag-driven send.
        val recorder = Recorder()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var lineReads = 0
        val io = ReplIo(
            readLine = { lineReads++; "y" }, // consent answer only
            readSecret = null,
            out = { out.add(it) },
            err = { err.add(it) },
        )
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--pin", OFFER, "--host-fp", ANCHOR),
            io, Theme(colors = false, interactive = true), Session(), recorder.send,
        )
        assertEquals(0, status)
        assertEquals(1, recorder.calls)
        assertEquals(OFFER, recorder.offerCode)
        assertEquals(ANCHOR, recorder.pin)
        assertEquals(1, lineReads)
        assertFalse((out + err).any { it.contains(OFFER) })
        assertFalse((out + err).any { it.contains(ANCHOR) })
    }

    @Test
    fun nonInteractiveHiddenPromptsStillUseTheLineReaderFallback() = runBlocking {
        // Piped stdin has no hidden-input seam; the non-TTY fallback is kept.
        val recorder = Recorder()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val answers = mutableListOf("", "") // empty offerCode and anchor => none
        val io = ReplIo(
            readLine = { if (answers.isEmpty()) null else answers.removeAt(0) },
            readSecret = null,
            out = { out.add(it) },
            err = { err.add(it) },
        )
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--yes"),
            io, Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(0, status)
        assertEquals(1, recorder.calls)
        assertNull(recorder.offerCode)
        assertNull(recorder.pin)
    }

    @Test
    fun guidedPromptsFillPeerFileOfferCodeAndAnchorInOrder() = runBlocking {
        val recorder = Recorder()
        val s = Sinks(listOf(TARGET, FILE_A, OFFER, ANCHOR))
        val status = ShellSendFlow.dispatch(
            listOf("send", "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(0, status)
        assertEquals(1, recorder.calls)
        assertEquals(TARGET, recorder.target)
        assertEquals(listOf(FILE_A), recorder.files)
        assertEquals(OFFER, recorder.offerCode)
        assertEquals(ANCHOR, recorder.pin)
        // offerCode and anchor are read through the hidden-input seam.
        assertEquals(2, s.hiddenReads)
        assertTrue(s.joined().contains("peer (host:port)"))
        assertTrue(s.joined().contains("file path"))
        assertTrue(s.joined().contains("offerCode"))
        assertTrue(s.joined().contains("TLS anchor"))
        assertFalse(s.joined().contains(OFFER))
        assertFalse(s.joined().contains(ANCHOR))
    }

    @Test
    fun emptyGuidedAnswersLeaveOfferAndAnchorUnset() = runBlocking {
        val recorder = Recorder()
        val s = Sinks(listOf(TARGET, FILE_A, "", ""))
        val status = ShellSendFlow.dispatch(
            listOf("send", "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(0, status)
        assertNull(recorder.offerCode)
        assertNull(recorder.pin)
    }

    @Test
    fun eofAtARequiredPromptCancelsAndAtOptionalPromptsMeansNone() = runBlocking {
        // Peer is answered, file is not: cancel before offer/anchor/consent.
        val recorder = Recorder()
        val s = Sinks(listOf(TARGET))
        val status = ShellSendFlow.dispatch(
            listOf("send", "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(2, status)
        assertEquals(0, recorder.calls)

        // Peer and file answered; EOF at the optional prompts leaves both null.
        val recorder2 = Recorder()
        val s2 = Sinks(listOf(TARGET, FILE_A))
        assertEquals(0, ShellSendFlow.dispatch(
            listOf("send", "--yes"),
            s2.io(), Theme.PLAIN, Session(), recorder2.send,
        ))
        assertEquals(1, recorder2.calls)
        assertNull(recorder2.offerCode)
        assertNull(recorder2.pin)
    }

    @Test
    fun rememberedTargetIsUsedWhenPeerIsOmitted() = runBlocking {
        val session = Session()
        session.observe(SessionState(currentTarget = "10.0.0.4:9000"))
        val recorder = Recorder()
        val s = Sinks(listOf(FILE_A))
        val status = ShellSendFlow.dispatch(
            listOf("send", "--yes"),
            s.io(), Theme.PLAIN, session, recorder.send,
        )
        assertEquals(0, status)
        assertEquals("10.0.0.4:9000", recorder.target)
        assertFalse(s.joined().contains("peer (host:port)"))
    }

    @Test
    fun hostileInputsAreRefusedWithFixedBodiesAndNoEcho() = runBlocking {
        val canary = "CANARY-DO-NOT-ECHO"
        val cases = listOf(
            listOf("send", "flit://t=$canary", FILE_A, "--yes"),
            listOf("send", "a\u001B${canary}", FILE_A, "--yes"),
            listOf("send", "$canary:99999", FILE_A, "--yes"),
            listOf("send", TARGET, "flit://t=$canary", "--yes"),
        )
        for (tokens in cases) {
            val recorder = Recorder()
            val s = Sinks()
            val status = ShellSendFlow.dispatch(tokens, s.io(), Theme.PLAIN, Session(), recorder.send)
            assertEquals(2, status, tokens.toString())
            assertEquals(0, recorder.calls, tokens.toString())
            assertFalse(s.joined().contains("CANARY"), tokens.toString())
            assertTrue(s.all().none { it.contains('\u001B') }, tokens.toString())
        }
    }

    @Test
    fun invalidOfferAndAnchorAreRefusedBeforeTheSeam() = runBlocking {
        val badOffer = Recorder()
        val offerSinks = Sinks()
        assertEquals(2, ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--pin", "has space", "--yes"),
            offerSinks.io(), Theme.PLAIN, Session(), badOffer.send,
        ))
        assertEquals(0, badOffer.calls)
        assertFalse(offerSinks.joined().contains("has space"))

        val badAnchor = Recorder()
        val anchorSinks = Sinks()
        assertEquals(2, ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--host-fp", "short", "--yes"),
            anchorSinks.io(), Theme.PLAIN, Session(), badAnchor.send,
        ))
        assertEquals(0, badAnchor.calls)
        assertFalse(anchorSinks.joined().contains("short"))

        // A second full 64-hex value is accepted as the anchor but never echoed.
        val good = Recorder()
        val goodSinks = Sinks()
        assertEquals(0, ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--host-fp", OTHER_ANCHOR, "--yes"),
            goodSinks.io(), Theme.PLAIN, Session(), good.send,
        ))
        assertEquals(OTHER_ANCHOR, good.pin)
        assertFalse(goodSinks.joined().contains(OTHER_ANCHOR))
    }

    @Test
    fun malformedValueFlagIsRefusedWithoutConsumingTheNextTokenAsASend() = runBlocking {
        val recorder = Recorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", "--pin"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(2, status)
        assertEquals(0, recorder.calls)
        assertTrue(s.joined().contains("invalid transfer option"))
    }

    @Test
    fun tooManyFilesAreRefusedBeforeTheSeam() = runBlocking {
        val many = (1..65).map { "/tmp/f$it" }
        val recorder = Recorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, *many.toTypedArray(), "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(2, status)
        assertEquals(0, recorder.calls)
        assertTrue(s.joined().contains("too many files"))
    }

    @Test
    fun sendPropagatesTheInjectedStatusCodeWithoutRelayingFailureText() = runBlocking {
        val recorder = Recorder(result = 3)
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(3, status)
        assertTrue(s.joined().contains("send failed"))
        assertFalse(s.joined().contains("3"))
    }

    @Test
    fun injectedFailureIsReportedWithAFixedBody() = runBlocking {
        val throwing: (String, List<String>, String?, String?) -> Int = { _, _, _, _ ->
            throw IllegalStateException("flit://t=CANARY secret")
        }
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--yes"),
            s.io(), Theme.PLAIN, Session(), throwing,
        )
        assertEquals(1, status)
        assertTrue(s.joined().contains("send failed"))
        assertFalse(s.joined().contains("CANARY"))
        assertFalse(s.joined().contains("secret"))
    }

    @Test
    fun sendDoesNotStoreOfferCodeAnchorOrTargetInTheSession() = runBlocking {
        val session = Session()
        val recorder = Recorder()
        val s = Sinks()
        assertEquals(0, ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--pin", OFFER, "--host-fp", ANCHOR, "--yes"),
            s.io(), Theme.PLAIN, session, recorder.send,
        ))
        assertNull(session.state.currentTarget)
        assertNull(session.state.currentPeerFp)
        assertTrue(session.secrets().isEmpty())
        assertEquals(listOf("list"), session.applyDefaults(listOf("list")))
    }

    @Test
    fun serveNeedsConsentAndRecordsTheBoundedBoundaryWithoutAutoAcceptChange() = runBlocking {
        val plainNo = Sinks()
        assertEquals(2, ShellSendFlow.dispatch(
            listOf("serve"), plainNo.io(), Theme.PLAIN, Session(), Recorder().send,
        ))
        assertTrue(plainNo.joined().contains("confirmation required"))
        assertTrue(plainNo.joined().contains("no listener started"))

        val plainYes = Sinks()
        val recorder = Recorder()
        assertEquals(0, ShellSendFlow.dispatch(
            listOf("serve", "--yes"), plainYes.io(), Theme.PLAIN, Session(), recorder.send,
        ))
        assertEquals(0, recorder.calls)
        assertTrue(plainYes.joined().contains("bounded helper"))
        assertTrue(plainYes.joined().contains("no auto-accept change"))
        assertFalse(plainYes.joined().contains("auto-accept enabled"))
        assertTrue(plainYes.all().none { it.contains('\u001B') })
    }

    @Test
    fun serveInTtyRequiresAnAffirmativeAnswer() = runBlocking {
        val interactive = Theme(colors = false, interactive = true)

        val accepted = Sinks(listOf("y"))
        assertEquals(0, ShellSendFlow.dispatch(
            listOf("serve"), accepted.io(), interactive, Session(), Recorder().send,
        ))
        assertTrue(accepted.joined().contains("allow incoming transfers?"))

        val declined = Sinks(listOf("no"))
        assertEquals(2, ShellSendFlow.dispatch(
            listOf("serve"), declined.io(), interactive, Session(), Recorder().send,
        ))
        assertTrue(declined.joined().contains("no listener started"))
        assertFalse(declined.joined().contains("bounded helper"))
    }

    @Test
    fun serveIgnoresValueFlagsWithoutStartingAnything() = runBlocking {
        val recorder = Recorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("serve", "--dir", "/tmp/incoming", "--port", "8443", "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(0, status)
        assertEquals(0, recorder.calls)
        assertTrue(s.joined().contains("bounded helper"))
        assertFalse(s.joined().contains("/tmp/incoming"))
    }

    @Test
    fun unknownCommandReturnsTwoWithoutCallingTheSeamOrEchoingTheToken() = runBlocking {
        val canary = "CANARY-COMMAND"
        val recorder = Recorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf(canary, TARGET, FILE_A, "--yes"),
            s.io(), Theme.PLAIN, Session(), recorder.send,
        )
        assertEquals(2, status)
        assertEquals(0, recorder.calls)
        assertFalse(s.joined().contains("CANARY"))
        assertTrue(s.all().isNotEmpty())
        assertTrue(s.all().none { it.contains('\u001B') })
    }

    @Test
    fun noSendOutputCarriesAnEscapeByteVersionOrFullPinUnderPlain() = runBlocking {
        val versionLike = "v9.8.7-beta"
        val outputs = ArrayList<String>()
        suspend fun collect(tokens: List<String>, answers: List<String> = emptyList()) {
            val s = Sinks(answers)
            ShellSendFlow.dispatch(tokens, s.io(), Theme.PLAIN, Session(), Recorder().send)
            outputs.addAll(s.all())
        }

        collect(listOf("send", TARGET, FILE_A, "--pin", OFFER, "--host-fp", ANCHOR, "--yes"))
        collect(listOf("send", TARGET, FILE_A))
        collect(listOf("send", "flit://t=CANARY", FILE_A, "--yes"))
        collect(listOf("serve", "--yes"))
        collect(listOf("serve"))
        collect(listOf("BOGUS", versionLike))

        assertTrue(outputs.isNotEmpty())
        assertTrue(outputs.none { it.contains('\u001B') })
        assertFalse(outputs.any { it.contains(versionLike) })
        assertFalse(outputs.any { it.contains("CANARY") })
        assertFalse(outputs.any { it.contains("flit://") })
        assertFalse(outputs.any { it.contains(ANCHOR) })
        assertFalse(outputs.any { it.contains(Regex("\\d+\\.\\d+")) })
    }

    // ==== relay send =========================================================

    private class RelayRecorder(var result: Int = 0) {
        var calls = 0
        var fp: String? = null
        var files: List<String> = emptyList()
        var pin: String? = null
        var relay: String? = null
        var token: String? = null

        val send: (String, List<String>, String?, String, String?) -> Int =
            { f, files, pin, relay, token ->
                calls++
                fp = f
                this.files = files
                this.pin = pin
                this.relay = relay
                this.token = token
                result
            }
    }

    @Test
    fun relaySendUsesTheReceiverFingerprintAndDefaultsTheAnchorToIt() = runBlocking {
        val direct = Recorder()
        val recorder = RelayRecorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf(
                "send", ANCHOR, FILE_A,
                "--relay", "127.0.0.1:53318", "--token", "RELAY-TOKEN", "--yes",
            ),
            s.io(), Theme.PLAIN, Session(), direct.send, recorder.send,
        )
        assertEquals(0, status)
        assertEquals(0, direct.calls, "relay must not use the direct seam")
        assertEquals(1, recorder.calls)
        assertEquals(ANCHOR, recorder.fp)
        assertEquals(ANCHOR, recorder.pin, "the receiver fingerprint is the TLS anchor by default")
        assertEquals("127.0.0.1:53318", recorder.relay)
        assertEquals("RELAY-TOKEN", recorder.token)
        assertEquals(listOf(FILE_A), recorder.files)
        assertFalse(s.joined().contains("RELAY-TOKEN"))
    }

    @Test
    fun explicitAnchorOverridesTheRelayDefaultAndIsNeverEchoed() = runBlocking {
        val recorder = RelayRecorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf(
                "send", ANCHOR, FILE_A, "--relay", "127.0.0.1:53318",
                "--host-fp", OTHER_ANCHOR, "--yes",
            ),
            s.io(), Theme.PLAIN, Session(), Recorder().send, recorder.send,
        )
        assertEquals(0, status)
        assertEquals(OTHER_ANCHOR, recorder.pin)
        assertFalse(s.joined().contains(OTHER_ANCHOR))
    }

    @Test
    fun relayRefusesAnAddressTargetAndNeverCallsEitherSeam() = runBlocking {
        val direct = Recorder()
        val recorder = RelayRecorder()
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", TARGET, FILE_A, "--relay", "127.0.0.1:53318", "--yes"),
            s.io(), Theme.PLAIN, Session(), direct.send, recorder.send,
        )
        assertEquals(2, status)
        assertEquals(0, direct.calls)
        assertEquals(0, recorder.calls)
        assertTrue(s.joined().contains("receiver fingerprint"))
    }

    @Test
    fun relayRefusesBadAddressAndMissingConsent() = runBlocking {
        val bad = Sinks()
        assertEquals(
            2, ShellSendFlow.dispatch(
                listOf("send", ANCHOR, FILE_A, "--relay", "127.0.0.1:bad", "--yes"),
                bad.io(), Theme.PLAIN, Session(), Recorder().send, RelayRecorder().send,
            ),
        )
        val noConsent = Sinks()
        val recorder = RelayRecorder()
        assertEquals(
            2, ShellSendFlow.dispatch(
                listOf("send", ANCHOR, FILE_A, "--relay", "127.0.0.1:53318"),
                noConsent.io(), Theme.PLAIN, Session(), Recorder().send, recorder.send,
            ),
        )
        assertEquals(0, recorder.calls)
    }

    @Test
    fun relayIsRefusedCleanlyWhenNoRelaySeamIsInjected() = runBlocking {
        val s = Sinks()
        val status = ShellSendFlow.dispatch(
            listOf("send", ANCHOR, FILE_A, "--relay", "127.0.0.1:53318", "--yes"),
            s.io(), Theme.PLAIN, Session(), Recorder().send,
        )
        assertEquals(2, status)
        assertTrue(s.joined().contains("not available"))
        assertFalse(s.joined().contains(ANCHOR))
    }

    // ==== serve job ==========================================================

    private class ServeRuntime {
        var starts = 0
        var lastArgv: List<String> = emptyList()
        var statusText = "serve idle"
        var stops = 0
        val start: (List<String>) -> Int = { argv -> starts++; lastArgv = argv; 0 }
        val status: () -> String = { statusText }
        val stop: () -> Unit = { stops++ }
    }

    private fun serveDispatch(tokens: List<String>, s: Sinks, r: ServeRuntime, yes: Boolean = true) =
        runBlocking {
            ShellSendFlow.dispatch(
                tokens, s.io(), Theme.PLAIN, Session(), Recorder().send,
                null, r.start, r.status, r.stop,
            )
        }

    @Test
    fun serveStartsARealBoundedHelperAfterConsent() {
        val s = Sinks()
        val r = ServeRuntime()
        assertEquals(0, serveDispatch(
            listOf("serve", "--dir", "/tmp/share", "--port", "53320", "--hidden", "--yes"), s, r,
        ))
        assertEquals(1, r.starts)
        assertEquals(listOf("serve", "--dir", "/tmp/share", "--port", "53320", "--hidden"), r.lastArgv)
        assertTrue(s.joined().contains("nearby devices can find this box"))
    }

    @Test
    fun serveRefusesWithoutConsentAndStartsNothing() {
        val s = Sinks()
        val r = ServeRuntime()
        assertEquals(
            2, runBlocking {
                ShellSendFlow.dispatch(
                    listOf("serve"), s.io(), Theme.PLAIN, Session(), Recorder().send,
                    null, r.start, r.status, r.stop,
                )
            },
        )
        assertEquals(0, r.starts)
        assertTrue(s.joined().contains("confirmation required"))
    }

    @Test
    fun serveStatusAndStopAreReachable() {
        val s = Sinks()
        val r = ServeRuntime()
        r.statusText = "serve running"
        assertEquals(0, serveDispatch(listOf("serve", "status"), s, r))
        assertTrue(s.joined().contains("serve running"))
        assertEquals(0, serveDispatch(listOf("serve", "stop"), s, r))
        assertEquals(1, r.stops)
    }
}
