package app.flit.share.harness.shell

import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.model.DownloadListResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE composition of the W3 transfer seams in their real call order:
 *
 * ```
 * DownloadTable.parseRowSpec / pick  ->  selection
 * ShellGetFlow.dispatch(list)        ->  DownloadTable.render + session.observe(lastList)
 * ShellGetFlow.dispatch(get)         ->  consent  ->  injected fetchFile  ->  verified summary
 * ```
 *
 * Nothing here opens a socket, reads a clock, reads a real console or calls a
 * one-shot `main`. The two network edges are injected fakes that ignore their
 * target/token arguments and return canned answers; the consent decision is
 * injected through [ReplIo.readLine] and the typed `--yes` token. All output is
 * captured in memory and rendered under [Theme.PLAIN].
 *
 * The assertions pin the security boundaries of the whole chain: a peer-supplied
 * file name or digest can never carry a bearer token, a version claim, an ESC
 * byte or a full 64-hex pin to a sink; a refusal or a cancelled consent never
 * reaches the injected fetch; and the status mapping separates success (0) from
 * a refused or failed transfer (non-zero).
 *
 * Only the exact signatures published in the W3 contract are used. Consent,
 * guard and decision types that have not landed yet are deliberately not named
 * here: the decision is observed only through the injected `io` and the call
 * counts of the injected fakes.
 */
class ShellTransferIntegrationTest {

    private class Sinks(var answer: String? = "y") {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var reads = 0

        fun io(): ReplIo = ReplIo(
            readLine = { reads++; answer },
            out = { out.add(it) },
            err = { err.add(it) },
        )

        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")
    }

    private class FetchFakes(
        var response: DownloadListResponse,
        var fileOk: Boolean = true,
    ) {
        val listTargets = mutableListOf<Triple<String, String, String?>>()
        val fileIds = mutableListOf<String>()
        val pins = mutableListOf<String?>()

        fun list(): (String, String, String?) -> DownloadListResponse? = { target, token, pin ->
            listTargets += Triple(target, token, pin)
            pins += pin
            response
        }

        fun file(): (String, String, String?, DownloadFile) -> Boolean = { _, _, pin, f ->
            pins += pin
            fileIds += f.id
            fileOk
        }
    }

    /**
     * Every dispatch gets an explicit TLS anchor so it reaches the injected seam
     * instead of refusing "TLS pin required". The submitted value is lowercase;
     * the command must canonicalise it to [CANONICAL_PIN] before either edge sees
     * it, and neither form may ever reach a sink.
     */
    private fun pinned(tokens: List<String>) = tokens + listOf("--host-fp", PIN_INPUT)

    @Test
    fun `transfer commands expose list and get in one Transfer group`() {
        val specs = ShellGetFlow.commands()
        assertEquals(listOf("list", "get"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Transfer" }, "all transfer commands share one group")
        val text = specs.joinToString("\n") { "${it.helpLine}\n${it.detail}" }
        assertClean(text)
    }

    @Test
    fun `row spec and pick compose one based opaque selection without leaking fields`() {
        val files = listOf(hostileFile("f01"), hostileFile("f02"), hostileFile("f03"))

        val one = DownloadTable.parseRowSpec("1", files.size)
        assertTrue(one is RowSpecResult.One)
        assertEquals(1, (one as RowSpecResult.One).index)
        val many = DownloadTable.parseRowSpec("1,3", files.size)
        assertTrue(many is RowSpecResult.Many)
        assertEquals(listOf(1, 3), (many as RowSpecResult.Many).indices)

        // Out-of-range, zero and non-numeric specs are refused, never resolved.
        assertTrue(DownloadTable.parseRowSpec("0", files.size) is RowSpecResult.Bad)
        assertTrue(DownloadTable.parseRowSpec("4", files.size) is RowSpecResult.Bad)
        assertTrue(DownloadTable.parseRowSpec("nope", files.size) is RowSpecResult.Bad)

        // One-based indices map to printed order; no hostile field is involved.
        assertEquals(listOf(files[0], files[2]), DownloadTable.pick(files, listOf(1, 3)))

        // The raw peer row is rendered directly, outside the session path: the
        // canaries are in fields the renderer scrubs, so assertClean stays real.
        val raw = rawHostileFile("f01")
        val out = mutableListOf<String>()
        DownloadTable.render(listOf(raw), Theme.PLAIN) { out.add(it) }
        assertTrue(out.isNotEmpty(), "render must emit at least one row")
        assertClean(out.joinToString("\n"))
    }

    @Test
    fun `raw hostile fields handed straight to the renderer never reach a sink`() {
        val raw = rawHostileFile("f01")
        val peerFields = listOf(raw.id, raw.fileName)

        // The canaries really were in the peer data: this is not a clean-file test.
        assertTrue(peerFields.any { it.contains(SECRET) }, "secret must be in the raw fields")
        assertTrue(peerFields.any { it.contains(VERSION) }, "version must be in the raw fields")
        assertTrue(peerFields.any { it.contains('\u001B') }, "ESC must be in the raw fields")
        assertEquals(FULL_PIN, raw.sha256, "full pin must be in the raw digest")

        val out = mutableListOf<String>()
        DownloadTable.render(listOf(raw), Theme.PLAIN) { out.add(it) }
        assertTrue(out.isNotEmpty(), "render must emit at least one row")
        assertClean(out.joinToString("\n"))
    }

    @Test
    fun `list dispatch renders rows stores opaque ids and leaves the fetch edge clean`() = runBlocking {
        val files = listOf(hostileFile("f01"), hostileFile("f02"), hostileFile("f03"))
        val s = Sinks()
        val f = FetchFakes(DownloadListResponse(files))
        val session = Session()

        val status = ShellGetFlow.dispatch(
            pinned(listOf("list", TARGET, "--token", TOKEN)), s.io(), Theme.PLAIN, session, f.list(), f.file(),
        )

        assertEquals(0, status)
        assertEquals(1, f.listTargets.size)
        assertEquals(listOf<String?>(CANONICAL_PIN), f.pins, "fetchList must receive the canonical TLS pin")
        assertTrue(f.fileIds.isEmpty(), "list never fetches a file")
        assertEquals(listOf("f01", "f02", "f03"), session.state.lastList.map { it.id })
        assertClean(s.joined())
    }

    @Test
    fun `get with row selection and consent fetches only chosen files with a clean summary`() = runBlocking {
        val files = listOf(hostileFile("f01"), hostileFile("f02"), hostileFile("f03"))
        val s = Sinks(answer = "y")
        val f = FetchFakes(DownloadListResponse(files), fileOk = true)
        val session = Session()
        session.observe(SessionState(lastList = files.map { it.toListRow() }))

        val status = ShellGetFlow.dispatch(
            pinned(listOf("get", TARGET, "1,3", "--token", TOKEN, "--dest", "downloads", "--yes")),
            s.io(), Theme.PLAIN, session, f.list(), f.file(),
        )

        assertEquals(0, status, "a verified, consented get succeeds")
        assertEquals(listOf("f01", "f03"), f.fileIds, "only selected rows are fetched")
        assertEquals(listOf<String?>(CANONICAL_PIN, CANONICAL_PIN), f.pins, "every fetchFile must receive the canonical TLS pin")
        assertClean(s.joined())
    }

    @Test
    fun `get without consent never reaches the fetch edge`() = runBlocking {
        val files = listOf(hostileFile("f01"), hostileFile("f02"))
        val s = Sinks(answer = null) // EOF / Ctrl-C at the consent prompt
        val f = FetchFakes(DownloadListResponse(files), fileOk = true)
        val session = Session()
        session.observe(SessionState(lastList = files.map { it.toListRow() }))

        // No --yes in non-TTY and no affirmative answer on the injected reader.
        val status = ShellGetFlow.dispatch(
            pinned(listOf("get", TARGET, "--all", "--token", TOKEN, "--dest", "downloads")),
            s.io(), Theme.PLAIN, session, f.list(), f.file(),
        )

        assertTrue(f.fileIds.isEmpty(), "cancelled consent must not move any bytes")
        assertClean(s.joined())
        // Consent decides whether bytes move; the status vocabulary may report a
        // cancel as a clean 0 or as a refusal, but it must never report a fetch.
        assertTrue(status == 0 || status in setOf(2, 3, 4))
    }

    @Test
    fun `get over the file cap refuses before the first file request`() = runBlocking {
        val files = (1..17).map { hostileFile("f%02d".format(it)) }
        val s = Sinks(answer = "yes")
        val f = FetchFakes(DownloadListResponse(files), fileOk = true)
        val session = Session()
        session.observe(SessionState(lastList = files.map { it.toListRow() }))

        val status = ShellGetFlow.dispatch(
            pinned(listOf("get", TARGET, "--all", "--token", TOKEN, "--dest", "downloads", "--yes")),
            s.io(), Theme.PLAIN, session, f.list(), f.file(),
        )

        assertTrue(status != 0, "an over-cap batch is a refusal")
        assertTrue(f.fileIds.isEmpty(), "caps are enforced before the first fetchFile call")
        assertClean(s.joined())
    }

    @Test
    fun `get with a rejected fetch maps to a non zero status and a clean error`() = runBlocking {
        val files = listOf(hostileFile("f01"))
        val s = Sinks(answer = "y")
        val f = FetchFakes(DownloadListResponse(files), fileOk = false)
        val session = Session()
        session.observe(SessionState(lastList = files.map { it.toListRow() }))

        val status = ShellGetFlow.dispatch(
            pinned(listOf("get", TARGET, "1", "--token", TOKEN, "--dest", "downloads", "--yes")),
            s.io(), Theme.PLAIN, session, f.list(), f.file(),
        )

        assertEquals(listOf("f01"), f.fileIds)
        assertEquals(listOf<String?>(CANONICAL_PIN), f.pins, "the fetchFile attempt must receive the canonical TLS pin")
        assertTrue(status != 0, "a failed fetch must not be reported as success")
        assertClean(s.joined())
    }

    @Test
    fun `unknown command maps to a refusal without echoing the token or moving bytes`() = runBlocking {
        val s = Sinks()
        val f = FetchFakes(DownloadListResponse(listOf(hostileFile("f01"))))
        val session = Session()

        val status = ShellGetFlow.dispatch(
            pinned(listOf("bogus", TOKEN, FULL_PIN)), s.io(), Theme.PLAIN, session, f.list(), f.file(),
        )

        assertEquals(2, status, "unknown transfer command is a bad-argument refusal")
        assertTrue(f.listTargets.isEmpty())
        assertTrue(f.fileIds.isEmpty())
        assertClean(s.joined())
    }

    @Test
    fun `every transfer path under plain is free of secret version full pin and escape`() = runBlocking {
        val files = listOf(hostileFile("f01"), hostileFile("f02"), hostileFile("f03"))
        val session = Session()
        val f = FetchFakes(DownloadListResponse(files), fileOk = true)
        val collected = ArrayList<String>()

        suspend fun run(tokens: List<String>, answer: String?) {
            val s = Sinks(answer)
            val status = ShellGetFlow.dispatch(tokens, s.io(), Theme.PLAIN, session, f.list(), f.file())
            assertTrue(status == 0 || status in setOf(2, 3, 4), "unexpected status $status for $tokens")
            collected.addAll(s.all())
        }

        run(pinned(listOf("list", TARGET, "--token", TOKEN)), null)
        session.observe(SessionState(lastList = files.map { it.toListRow() }))
        run(pinned(listOf("get", TARGET, "1,3", "--token", TOKEN, "--dest", "downloads", "--yes")), "yes")
        run(pinned(listOf("get", TARGET, "--all", "--token", TOKEN, "--dest", "downloads")), null)
        run(pinned(listOf("bogus", SECRET, TOKEN)), null)

        val text = collected.joinToString("\n")
        assertTrue(text.isNotBlank())
        assertClean(text)
    }

    /**
     * Catalogue row for the fetchList/session composition path. Its name is in
     * the shape Session.usable and safeRows accept: no control byte and no
     * canary, so `list` stores it and `get` can select it. The digest is still a
     * full pin on purpose: the renderer must shorten it before any sink.
     */
    private fun hostileFile(id: String) = DownloadFile(
        id = id,
        fileName = "name-$id",
        size = 1024L,
        sha256 = FULL_PIN,
    )

    /**
     * The unsanitised peer row, passed straight to DownloadTable.render. Every
     * canary sits in a field the renderer is required to scrub: a smuggled
     * secret/version/ESC makes the id fail its closed shape, the name carries an
     * ESC and a version claim, and the digest is a full 64-hex pin. This row is
     * deliberately never offered to Session, which would drop it outright.
     */
    private fun rawHostileFile(id: String) = DownloadFile(
        id = "$SECRET $VERSION \u001B $id",
        fileName = "$VERSION \u001B name-$id",
        size = 1024L,
        sha256 = FULL_PIN,
    )

    /** Remembered row: the fixture already sanitised the name, so no rewrite. */
    private fun DownloadFile.toListRow() = ListRow(
        id = id,
        name = fileName,
        size = size,
        sha256 = sha256,
    )

    /** No ESC, bearer token, secret, version claim or full 64-hex pin may escape. */
    private fun assertClean(text: String) {
        assertFalse(text.contains('\u001B'), "ESC byte reached a sink")
        assertFalse(text.contains(SECRET), "secret reached a sink")
        assertFalse(text.contains(VERSION), "version reached a sink")
        assertFalse(text.contains(TOKEN), "bearer token reached a sink")
        assertFalse(text.contains(FULL_PIN), "full pin reached a sink")
        assertFalse(text.contains(CANONICAL_PIN), "canonical TLS pin reached a sink")
        assertFalse(text.contains(PIN_INPUT), "submitted TLS pin reached a sink")
        assertFalse(Regex("[0-9A-Fa-f]{64,}").containsMatchIn(text), "64-hex pin reached a sink")
    }

    private companion object {
        const val TARGET = "192.168.1.10:8443"
        // 22-char URL-safe, high-diversity value: structurally a strong token,
        // but a recognizable canary so an echo is caught by assertClean.
        const val TOKEN = "BearerTok9X7Qm2Lp4Zr8S"
        /** Submitted lowercase TLS anchor, deliberately distinct from the digest canary. */
        val PIN_INPUT: String = "c".repeat(64)
        /** Canonical uppercase form that must reach both fetch edges and never a sink. */
        val CANONICAL_PIN: String = "C".repeat(64)
        const val SECRET = "TOPSECRET-CANARY-1234"
        const val VERSION = "v9.9.9-VERSION-CANARY"
        val FULL_PIN: String = "A".repeat(64)
    }
}
