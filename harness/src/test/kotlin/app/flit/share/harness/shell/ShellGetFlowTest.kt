package app.flit.share.harness.shell

import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.model.DownloadListResponse
import java.util.ArrayDeque
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure tests for the shell's list/get flow. Both fetch seams are injected, so
 * no socket, TLS handshake, host or discovery job is started. Everything runs
 * on [Theme.PLAIN] unless a test explicitly asks for a TTY, and every output
 * sink is captured in memory so secret, version, pin and ESC leaks are visible.
 *
 * Every fetch now requires a canonical 64-hex TLS pin. Tests supply it either
 * with `--host-fp` or through the hidden-input seam; pin-specific tests prove
 * that an announced fingerprint is never accepted as an anchor.
 */
class ShellGetFlowTest {

    private companion object {
        const val TARGET = "192.168.1.9:8877"
        const val TOKEN = "strong-download-token-42"
        const val BYTES = 512L * 1024 * 1024
        /** Canonical (uppercase) form of every pin handed to a fetch edge. */
        val PIN: String = "A".repeat(64)
        /** Accepted input that must be canonicalised before any fetch. */
        val PIN_LOWER: String = "a".repeat(64)
    }

    private class Sinks {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val answers = ArrayDeque<String>()
        /** Token returned when --token is absent. */
        var secret: CharArray? = null
        /** Pin returned when --host-fp is absent; falls back to [secret]. */
        var pinSecret: CharArray? = null
        /** When false, no hidden-input seam is exposed to the command. */
        var hiddenAvailable = true
        val prompts = mutableListOf<String>()
        val handedToken = mutableListOf<CharArray?>()
        val handedPin = mutableListOf<CharArray?>()

        fun io(interactive: Boolean = false): ReplIo = ReplIo(
            readLine = { answers.pollFirst() },
            out = { out.add(it) },
            err = { err.add(it) },
            readSecret = if (!hiddenAvailable) null else { label ->
                prompts.add(label)
                val isPin = label.contains("pin", ignoreCase = true)
                val value = if (isPin) pinSecret ?: secret else secret
                val copy = value?.copyOf()
                (if (isPin) handedPin else handedToken).add(copy)
                copy
            },
        )

        fun joined(): String = (out + err).joinToString("\n")
    }

    private fun files(n: Int, size: Long = 8L): List<DownloadFile> = (1..n).map { i ->
        DownloadFile(
            id = "f$i",
            fileName = "file$i.txt",
            size = size,
            sha256 = "%02x".format(i).repeat(32),
        )
    }

    private fun sessionWith(catalogue: List<DownloadFile>) = Session(
        SessionState(
            currentTarget = TARGET,
            lastList = catalogue.map { ListRow(it.id, it.fileName, it.size, it.sha256) },
        ),
    )

    private fun clean(catalogue: List<DownloadFile>): String {
        val text = catalogue.joinToString(" ") { it.fileName + it.sha256 + it.id }
        return text
    }

    // ==== command surface =====================================================

    @Test
    fun commandsAreExactlyTwoTransferSpecsWithTheSettledAliases() {
        val specs = ShellGetFlow.commands()
        assertEquals(listOf("list", "get"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Transfer" })
        assertTrue(specs.all { it.available })
        assertEquals(setOf("ls", "dir"), specs[0].aliases)
        assertEquals(setOf("dl", "download", "fetch"), specs[1].aliases)
        specs.forEach { spec ->
            val text = spec.helpLine + spec.detail
            assertTrue(text.isNotBlank())
            assertFalse(text.any { it.isISOControl() })
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text))
            assertFalse(text.contains("flit://"))
            assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text))
        }
    }

    // ==== list ================================================================

    @Test
    fun listFetchesRendersThroughTheTableAndRemembersValidatedRows() = runBlocking {
        val catalogue = files(3)
        val seen = mutableListOf<Triple<String, String, String?>>()
        val s = Sinks()
        val session = Session(SessionState(currentTarget = TARGET))

        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, session,
            fetchList = { target, token, pin ->
                seen.add(Triple(target, token, pin))
                DownloadListResponse(catalogue)
            },
            fetchFile = { _, _, _, _ -> error("list must not request file bytes") },
        )

        assertEquals(0, status)
        assertEquals(listOf<Triple<String, String, String?>>(Triple(TARGET, TOKEN, PIN)), seen)
        assertEquals(catalogue.map { it.id }, session.state.lastList.map { it.id })
        assertEquals(catalogue[1].fileName, session.state.lastList[1].name)
        assertTrue(s.joined().contains("file1.txt"))
    }

    @Test
    fun listAcceptsAnExplicitTargetAndInlineTokenAndPinFlags() = runBlocking {
        val s = Sinks()
        val seen = mutableListOf<Triple<String, String, String?>>()
        ShellGetFlow.dispatch(
            listOf("list", "192.168.1.20:9000", "--token=$TOKEN", "--host-fp=$PIN"),
            s.io(), Theme.PLAIN, Session(),
            fetchList = { target, token, pin ->
                seen.add(Triple(target, token, pin)); DownloadListResponse(files(1))
            },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(listOf<Triple<String, String, String?>>(Triple("192.168.1.20:9000", TOKEN, PIN)), seen)
    }

    @Test
    fun listUsesTheHiddenInputSeamAndWipesTheCharArray() = runBlocking {
        val s = Sinks()
        s.secret = TOKEN.toCharArray()
        val seen = mutableListOf<String>()
        val status = ShellGetFlow.dispatch(
            listOf("list", "--host-fp", PIN),
            s.io(), Theme.PLAIN, Session(SessionState(currentTarget = TARGET)),
            fetchList = { _, token, _ -> seen.add(token); DownloadListResponse(files(1)) },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(0, status)
        assertEquals(listOf(TOKEN), seen)
        assertEquals(listOf("download token"), s.prompts)
        assertEquals(1, s.handedToken.size)
        assertTrue(s.handedToken[0]!!.all { it == '\u0000' })
    }

    @Test
    fun listWithAnEmptyCataloguePrintsTheFixedLineAndKeepsNoRows() = runBlocking {
        val s = Sinks()
        val session = Session(SessionState(currentTarget = TARGET))
        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> DownloadListResponse(emptyList()) },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(0, status)
        assertTrue(s.joined().contains("(no files shared)"))
        assertTrue(session.state.lastList.isEmpty())
    }

    @Test
    fun listDropsInvalidRowsAndClearsTheStaleNumberedList() = runBlocking {
        val s = Sinks()
        val session = sessionWith(files(2))
        val bad = listOf(DownloadFile("bad-id", "bad.txt", 4L, "not-a-digest"))
        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> DownloadListResponse(bad) },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(0, status)
        assertTrue(s.joined().contains("(no files shared)"))
        assertTrue(session.state.lastList.isEmpty())
    }

    @Test
    fun rowsThenEmptyThenGetAllFetchesNothing() = runBlocking {
        val s = Sinks()
        val session = Session(SessionState(currentTarget = TARGET))
        val listTokens = listOf("list", "--token", TOKEN, "--host-fp", PIN)

        assertEquals(0, ShellGetFlow.dispatch(
            listTokens, s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> DownloadListResponse(files(2)) },
            fetchFile = { _, _, _, _ -> error("list must not request file bytes") },
        ))
        assertEquals(2, session.state.lastList.size)

        assertEquals(0, ShellGetFlow.dispatch(
            listTokens, s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> DownloadListResponse(emptyList()) },
            fetchFile = { _, _, _, _ -> error("list must not request file bytes") },
        ))
        assertTrue(session.state.lastList.isEmpty())

        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("get needs --all") })
    }

    @Test
    fun listRefusesAPinShapedIdSoNoFullPinReachesTheTable() = runBlocking {
        val s = Sinks()
        val pin = "a".repeat(64)
        val forged = listOf(DownloadFile(pin, "pin.txt", 4L, "b".repeat(64)))
        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, Session(SessionState(currentTarget = TARGET)),
            fetchList = { _, _, _ -> DownloadListResponse(forged) },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(0, status)
        assertFalse(s.joined().contains(pin))
        assertTrue(s.joined().contains("(no files shared)"))
    }

    @Test
    fun listRefusalUsesStatusThreeAndDoesNotOverwriteTheSnapshot() = runBlocking {
        val s = Sinks()
        val session = sessionWith(files(2))
        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> null },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(3, status)
        assertTrue(s.err.any { it.contains("download list refused") })
        assertEquals(2, session.state.lastList.size)
    }

    @Test
    fun listWithoutATargetOrTokenRefusesBeforeAnyFetch() = runBlocking {
        val s = Sinks()
        var calls = 0
        val noTarget = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, Session(),
            fetchList = { _, _, _ -> calls++; null },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(2, noTarget)
        val noToken = ShellGetFlow.dispatch(
            listOf("list", "--host-fp", PIN),
            s.io(), Theme.PLAIN, Session(SessionState(currentTarget = TARGET)),
            fetchList = { _, _, _ -> calls++; null },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(2, noToken)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("no target selected") })
        assertTrue(s.err.any { it.contains("download token required") })
    }

    // ==== list: mandatory TLS pin =============================================

    @Test
    fun listCanonicalisesAHostFpBeforeTheFetchAndNeverEchoesIt() = runBlocking {
        val s = Sinks()
        val seen = mutableListOf<String?>()
        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN_LOWER),
            s.io(), Theme.PLAIN, Session(SessionState(currentTarget = TARGET)),
            fetchList = { _, _, pin -> seen.add(pin); DownloadListResponse(files(1)) },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(0, status)
        assertEquals(listOf<String?>(PIN), seen)
        val text = s.joined()
        assertFalse(text.contains(PIN_LOWER))
        assertFalse(text.contains(PIN))
    }

    @Test
    fun listUsesTheHiddenPromptForItsPinAndWipesTheCharArray() = runBlocking {
        val s = Sinks()
        s.pinSecret = PIN_LOWER.toCharArray()
        val seen = mutableListOf<String?>()
        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN),
            s.io(), Theme.PLAIN, Session(SessionState(currentTarget = TARGET)),
            fetchList = { _, _, pin -> seen.add(pin); DownloadListResponse(files(1)) },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(0, status)
        assertEquals(listOf<String?>(PIN), seen)
        assertTrue("TLS pin" in s.prompts)
        assertEquals(1, s.handedPin.size)
        assertTrue(s.handedPin[0]!!.all { it == '\u0000' })
        assertFalse(s.joined().contains(PIN))
        assertTrue(s.handedToken.isEmpty(), "explicit --token needs no hidden token prompt")
    }

    @Test
    fun listRefusesMissingInvalidOrConflictingPinsBeforeAnyFetch() = runBlocking {
        val session = Session(SessionState(currentTarget = TARGET))

        // No --host-fp and no hidden seam: fail closed with a fixed line.
        val missing = Sinks().also { it.hiddenAvailable = false }
        var calls = 0
        assertEquals(2, ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN), missing.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> calls++; null },
            fetchFile = { _, _, _, _ -> false },
        ))
        assertTrue(missing.err.any { it.contains("TLS pin required") })

        // Present but not a canonical 64-hex value.
        val short = Sinks()
        assertEquals(2, ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", "abc123"),
            short.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> calls++; null },
            fetchFile = { _, _, _, _ -> false },
        ))
        assertTrue(short.err.any { it.contains("invalid TLS pin") })

        // Non-hex character inside an otherwise full-length value.
        val nonHex = Sinks()
        assertEquals(2, ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", "z".repeat(64)),
            nonHex.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> calls++; null },
            fetchFile = { _, _, _, _ -> false },
        ))
        assertTrue(nonHex.err.any { it.contains("invalid TLS pin") })

        // Two different values fail closed in the lexer, before any request.
        val conflict = Sinks()
        assertEquals(2, ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN, "--host-fp", PIN_LOWER),
            conflict.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> calls++; null },
            fetchFile = { _, _, _, _ -> false },
        ))
        assertTrue(conflict.err.any { it.contains("invalid arguments") })
        assertEquals(0, calls)
    }

    @Test
    fun listNeverTreatsAnAnnouncedFingerprintAsItsPin() = runBlocking {
        // currentPeerFp is set by discovery's `use` from an UNVERIFIED announce.
        val s = Sinks().also { it.hiddenAvailable = false }
        val session = Session(SessionState(currentTarget = TARGET, currentPeerFp = PIN))
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN),
            s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> calls++; DownloadListResponse(files(1)) },
            fetchFile = { _, _, _, _ -> false },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("TLS pin required") })
        assertFalse(s.joined().contains(PIN))
    }

    // ==== get: selection ======================================================

    @Test
    fun getAllWithInlineYesFetchesEveryConfirmedRowAndPrintsVerifiedSummary() = runBlocking {
        val catalogue = files(3)
        val s = Sinks()
        val got = mutableListOf<DownloadFile>()
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { target, token, pin, file ->
                assertEquals(TARGET, target)
                assertEquals(TOKEN, token)
                assertEquals(PIN, pin)
                got.add(file)
                true
            },
        )
        assertEquals(0, status)
        assertEquals(catalogue.map { it.id }, got.map { it.id })
        assertTrue(s.joined().contains("verified 3 files, 24 bytes"))
    }

    @Test
    fun getAcceptsAliasesAndRowSpecsFromTheTable() = runBlocking {
        val catalogue = files(4)
        val s = Sinks()
        val got = mutableListOf<DownloadFile>()
        val status = ShellGetFlow.dispatch(
            listOf("fetch", "2", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, file -> got.add(file); true },
        )
        assertEquals(0, status)
        assertEquals(listOf("f2"), got.map { it.id })
        assertTrue(s.joined().contains("verified 1 file, 8 bytes"))
    }

    @Test
    fun getUsesDownloadTablePickAndPreservesTypedRowOrder() = runBlocking {
        val catalogue = files(3)
        val s = Sinks()
        val got = mutableListOf<DownloadFile>()
        val status = ShellGetFlow.dispatch(
            listOf("get", "2,1", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, file -> got.add(file); true },
        )
        assertEquals(0, status)
        assertEquals(listOf("f2", "f1"), got.map { it.id })
    }

    @Test
    fun getAcceptsOpaqueIdsAndRefusesUnknownOnes() = runBlocking {
        val catalogue = files(3)
        val s = Sinks()
        val got = mutableListOf<DownloadFile>()
        val known = ShellGetFlow.dispatch(
            listOf("get", "--id", "f3", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, file -> got.add(file); true },
        )
        assertEquals(0, known)
        assertEquals(listOf("f3"), got.map { it.id })

        val other = Sinks()
        var calls = 0
        val unknown = ShellGetFlow.dispatch(
            listOf("get", "--id", "missing", "--yes", "--token", TOKEN, "--host-fp", PIN),
            other.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, unknown)
        assertEquals(0, calls)
    }

    @Test
    fun getRefusesMixedSelectionModesAndOutOfRangeRows() = runBlocking {
        val catalogue = files(2)
        val mixed = Sinks()
        var calls = 0
        val badMix = ShellGetFlow.dispatch(
            listOf("get", "--all", "--id", "f1", "--yes", "--token", TOKEN, "--host-fp", PIN),
            mixed.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, badMix)

        val range = Sinks()
        val badRow = ShellGetFlow.dispatch(
            listOf("get", "9", "--yes", "--token", TOKEN, "--host-fp", PIN),
            range.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, badRow)
        assertEquals(0, calls)
    }

    @Test
    fun getWithoutASelectionRefusesBeforeAnyFetch() = runBlocking {
        val s = Sinks()
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(files(2)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("get needs --all") })
    }

    // ==== get: caps and consent ================================================

    @Test
    fun getEnforcesTheFileCapBeforeTheFirstFileRequest() = runBlocking {
        val s = Sinks()
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(files(17)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(3, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("batch exceeds the file cap") })
    }

    @Test
    fun getEnforcesTheByteCapBeforeTheFirstFileRequest() = runBlocking {
        val s = Sinks()
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(files(1, BYTES + 1)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(3, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("batch exceeds the byte cap") })
    }

    @Test
    fun getByteCapFailsClosedBeforeALongOverflow() = runBlocking {
        // Two rows of 2^62 sum to 2^63, which wraps to Long.MIN_VALUE. A plain
        // sumOf check would let the negative total through and request bytes.
        val huge = 1L shl 62
        val s = Sinks()
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(files(2, huge)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(3, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("batch exceeds the byte cap") })
    }

    @Test
    fun getOffTtyNeedsTypedYesAndMovesNoBytesWithoutIt() = runBlocking {
        val s = Sinks()
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(files(2)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(3, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("confirmation requires --yes in a non-TTY session") })
    }

    @Test
    fun getOnATtyReadsOneAnswerAndAcceptsOnlyAnAffirmative() = runBlocking {
        val catalogue = files(2)
        val interactive = Theme(colors = false, interactive = true)

        val declined = Sinks()
        declined.answers.add("no")
        var calls = 0
        val no = ShellGetFlow.dispatch(
            listOf("get", "--all", "--token", TOKEN, "--host-fp", PIN),
            declined.io(interactive = true), interactive, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(3, no)
        assertEquals(0, calls)
        assertTrue(declined.joined().contains("cancelled — nothing fetched"))

        val granted = Sinks()
        granted.answers.add("yes")
        val got = mutableListOf<DownloadFile>()
        val yes = ShellGetFlow.dispatch(
            listOf("get", "--all", "--token", TOKEN, "--host-fp", PIN),
            granted.io(interactive = true), interactive, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, file -> got.add(file); true },
        )
        assertEquals(0, yes)
        assertEquals(2, got.size)
        assertTrue(granted.joined().contains("verified 2 files"))
    }

    @Test
    fun getStopsAtTheFirstFailedWriteAndNeverReportsVerified() = runBlocking {
        val s = Sinks()
        val got = mutableListOf<DownloadFile>()
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(files(3)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, file ->
                got.add(file)
                file.id != "f2"
            },
        )
        assertEquals(3, status)
        assertEquals(listOf("f1", "f2"), got.map { it.id })
        assertFalse(s.joined().contains("verified"))
        assertTrue(s.err.any { it.contains("download failed") })
    }

    // ==== get: mandatory TLS pin ==============================================

    @Test
    fun getRequiresAPinBeforeTheFirstFileRequest() = runBlocking {
        val s = Sinks().also { it.hiddenAvailable = false }
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN),
            s.io(), Theme.PLAIN, sessionWith(files(2)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("TLS pin required") })
    }

    @Test
    fun getPassesTheCanonicalPinToEveryFetchFileAndNeverEchoesIt() = runBlocking {
        val s = Sinks()
        val seen = mutableListOf<String?>()
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN_LOWER),
            s.io(), Theme.PLAIN, sessionWith(files(3)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, pin, _ -> seen.add(pin); true },
        )
        assertEquals(0, status)
        assertEquals(listOf<String?>(PIN, PIN, PIN), seen)
        val text = s.joined()
        assertFalse(text.contains(PIN))
        assertFalse(text.contains(PIN_LOWER))
    }

    @Test
    fun getReadsThePinFromTheHiddenPromptAndWipesTheCharArray() = runBlocking {
        val s = Sinks()
        s.pinSecret = PIN_LOWER.toCharArray()
        val seen = mutableListOf<String?>()
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN),
            s.io(), Theme.PLAIN, sessionWith(files(2)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, pin, _ -> seen.add(pin); true },
        )
        assertEquals(0, status)
        assertEquals(listOf<String?>(PIN, PIN), seen)
        assertTrue("TLS pin" in s.prompts)
        assertEquals(1, s.handedPin.size)
        assertTrue(s.handedPin[0]!!.all { it == '\u0000' })
        assertFalse(s.joined().contains(PIN))
    }

    @Test
    fun getRefusesAnInvalidPinAfterConsentButBeforeAnyFetch() = runBlocking {
        val s = Sinks()
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", "not-a-pin"),
            s.io(), Theme.PLAIN, sessionWith(files(2)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("invalid TLS pin") })
    }

    @Test
    fun getNeverTreatsAnAnnouncedFingerprintAsItsPin() = runBlocking {
        val s = Sinks().also { it.hiddenAvailable = false }
        val session = sessionWith(files(2)).also {
            it.observe(SessionState(currentPeerFp = PIN))
        }
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN),
            s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("TLS pin required") })
        assertFalse(s.joined().contains(PIN))
    }

    @Test
    fun getOnAnInteractiveTtyWithoutHiddenInputFailsClosedBeforeAnyFetch() = runBlocking {
        val interactive = Theme(colors = false, interactive = true)
        val s = Sinks().also {
            it.hiddenAvailable = false
            it.answers.add("yes") // TTY consent; must not become a pin source
        }
        var calls = 0
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--token", TOKEN),
            s.io(interactive = true), interactive, sessionWith(files(2)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("hidden input unavailable") })
    }

    // ==== output safety and routing ===========================================

    @Test
    fun resolvedTokenInAFileNameIsMaskedInListAndGet() = runBlocking {
        val name = "report-$TOKEN.txt"
        val digest = "a".repeat(64)

        val listed = Sinks()
        val listSession = Session(SessionState(currentTarget = TARGET))
        assertEquals(0, ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            listed.io(), Theme.PLAIN, listSession,
            fetchList = { _, _, _ -> DownloadListResponse(listOf(DownloadFile("f1", name, 4L, digest))) },
            fetchFile = { _, _, _, _ -> error("list must not request file bytes") },
        ))
        assertFalse(listed.joined().contains(TOKEN))
        assertTrue(listSession.state.lastList.all { !it.name.contains(TOKEN) })

        val fetched = Sinks()
        val getSession = Session(SessionState(
            currentTarget = TARGET,
            lastList = listOf(ListRow("f1", name, 4L, digest)),
        ))
        assertEquals(0, ShellGetFlow.dispatch(
            listOf("get", "--id", "f1", "--yes", "--token", TOKEN, "--host-fp", PIN),
            fetched.io(), Theme.PLAIN, getSession,
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> true },
        ))
        assertFalse(fetched.joined().contains(TOKEN))
        assertTrue(fetched.joined().contains(ShellRedact.MASK))
    }

    @Test
    fun fourComponentVersionClaimInAFileNameIsMasked() = runBlocking {
        val s = Sinks()
        val session = Session(SessionState(
            currentTarget = TARGET,
            lastList = listOf(ListRow("app", "app-1.2.3.4.bin", 4L, "b".repeat(64))),
        ))
        val status = ShellGetFlow.dispatch(
            listOf("get", "--id", "app", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, session,
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> true },
        )
        assertEquals(0, status)
        assertFalse(s.joined().contains("1.2.3"))
        assertFalse(Regex("\\d+\\.\\d+\\.\\d+").containsMatchIn(s.joined()))
        assertTrue(s.joined().contains(ShellRedact.MASK))
    }

    @Test
    fun getOutputCarriesNoTokenDigestFullPinVersionOrEscapeByte() = runBlocking {
        val catalogue = files(3)
        val s = Sinks()
        ShellGetFlow.dispatch(
            listOf("get", "--all", "--yes", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, sessionWith(catalogue),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> true },
        )
        val text = s.joined()
        assertFalse(text.contains(TOKEN))
        assertFalse(text.contains(clean(catalogue)))
        catalogue.forEach { assertFalse(text.contains(it.sha256)) }
        assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text))
        // A single decimal point is a byte unit from the table (e.g. "8.0 B");
        // a version claim needs at least three dotted components.
        assertFalse(Regex("\\d+\\.\\d+\\.\\d+").containsMatchIn(text))
        assertFalse(Regex("\\b(?:version|ver|v)\\d", RegexOption.IGNORE_CASE).containsMatchIn(text))
        assertFalse(text.contains("flit://"))
        assertFalse(text.any { it == '\u001B' })
    }

    @Test
    fun listOutputCarriesNoFullPinVersionOrEscapeByte() = runBlocking {
        val catalogue = files(3)
        val s = Sinks()
        ShellGetFlow.dispatch(
            listOf("list", "--token", TOKEN, "--host-fp", PIN),
            s.io(), Theme.PLAIN, Session(SessionState(currentTarget = TARGET)),
            fetchList = { _, _, _ -> DownloadListResponse(catalogue) },
            fetchFile = { _, _, _, _ -> false },
        )
        val text = s.joined()
        catalogue.forEach { assertFalse(text.contains(it.sha256)) }
        assertFalse(Regex("[0-9A-Fa-f]{64}").containsMatchIn(text))
        // Byte cells such as "8.0 B" are not version claims.
        assertFalse(Regex("\\d+\\.\\d+\\.\\d+").containsMatchIn(text))
        assertFalse(Regex("\\b(?:version|ver|v)\\d", RegexOption.IGNORE_CASE).containsMatchIn(text))
        assertFalse(text.any { it == '\u001B' })
    }

    @Test
    fun unknownCommandAndUnknownFlagUseFixedBodiesAndNoFetch() = runBlocking {
        val s = Sinks()
        var calls = 0
        val unknown = ShellGetFlow.dispatch(
            listOf("something-else"),
            s.io(), Theme.PLAIN, Session(),
            fetchList = { _, _, _ -> calls++; null },
            fetchFile = { _, _, _, _ -> calls++; false },
        )
        assertEquals(2, unknown)
        val badFlag = Sinks()
        val status = ShellGetFlow.dispatch(
            listOf("get", "--all", "--surprise", "--yes", "--token", TOKEN, "--host-fp", PIN),
            badFlag.io(), Theme.PLAIN, sessionWith(files(2)),
            fetchList = { _, _, _ -> error("get must not re-list") },
            fetchFile = { _, _, _, _ -> calls++; true },
        )
        assertEquals(2, status)
        assertEquals(0, calls)
        assertTrue(s.err.any { it.contains("unknown transfer command") })
        assertTrue(badFlag.err.any { it.contains("invalid arguments") })
        assertFalse(s.joined().contains("something-else"))
    }
}
