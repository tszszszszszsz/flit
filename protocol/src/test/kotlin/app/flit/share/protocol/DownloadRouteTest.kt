package app.flit.share.protocol

import app.flit.share.protocol.client.ProtocolClient
import app.flit.share.protocol.client.SendTarget
import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.model.DownloadListResponse
import app.flit.share.protocol.model.WireJson
import app.flit.share.protocol.server.DownloadCatalogue
import app.flit.share.protocol.server.DownloadFailureLimiter
import app.flit.share.protocol.server.DownloadGrant
import app.flit.share.protocol.server.DownloadGrantResult
import app.flit.share.protocol.server.HttpExchange
import app.flit.share.protocol.server.ProtocolServer
import app.flit.share.protocol.server.ServerConfig
import app.flit.share.protocol.server.ServerCore
import app.flit.share.protocol.server.ServerDelegate
import app.flit.share.protocol.tls.TlsIdentity
import app.flit.share.protocol.transport.PipePair
import app.flit.share.protocol.transport.SimLinkProvider
import app.flit.share.protocol.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The two guarded GET routes on both carriers: every refusal is fixed text,
 * the feature is off unless every switch is on, a delegate answer is never
 * implicitly a grant, and the file body is bounded before it is buffered.
 */
class DownloadRouteTest {

    private class FakeExchange(
        override val method: String,
        override val path: String,
        private val requestHeaders: Map<String, String> = emptyMap(),
        private val params: Map<String, String> = emptyMap(),
        override val origin: String = "127.0.0.1",
        override val maxBinaryResponseBytes: Long = DownloadCatalogue.MAX_FILE_BYTES,
    ) : HttpExchange {
        var status: Int = 0
        var text: String = ""
        var bytes: ByteArray? = null
        var responseHeaders: Map<String, String> = emptyMap()
        var responses: Int = 0
            private set

        override fun query(name: String): String? = params[name] ?: path.substringAfter('?', "")
            .split('&').firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.let { URLDecoder.decode(it, "UTF-8") }

        override fun header(name: String): String? = requestHeaders[name.lowercase()]

        override suspend fun readBody(buf: ByteArray, offset: Int, len: Int): Int = 0

        private fun record() { responses++ }

        override suspend fun respondText(status: Int, contentType: String, body: String) {
            record(); this.status = status; text = body
        }

        override suspend fun respondText(status: Int, contentType: String, body: String, headers: Map<String, String>) {
            record(); this.status = status; text = body
            responseHeaders = headers.entries.associate { it.key.lowercase() to it.value }
        }

        override suspend fun respondBytes(status: Int, contentType: String, bytes: ByteArray, headers: Map<String, String>) {
            record(); this.status = status; this.bytes = bytes
            responseHeaders = headers.entries.associate { it.key.lowercase() to it.value }
        }

        override suspend fun respondStatus(status: Int) {
            record(); this.status = status
        }
    }

    private fun dir(): Path = Files.createTempDirectory("dl-route")

    private fun core(
        share: Path? = null,
        gate: Boolean = false,
        token: String? = null,
        delegate: ServerDelegate = object : ServerDelegate {},
        grantByDefault: Boolean = false,
        viaRelay: Boolean = false,
    ) = ServerCore(
        TlsIdentity.generate(),
        ServerConfig(
            tls = false, destDir = dir(), shareDir = share,
            downloadGate = { gate }, downloadToken = { token },
            downloadGrantByDefault = grantByDefault, downloadViaRelay = viaRelay,
        ),
        delegate,
    )

    private fun tokenHeader(value: String): Map<String, String> =
        mapOf(Protocol.HEADER_DOWNLOAD_TOKEN.lowercase() to value)

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private suspend fun getList(server: ServerCore, value: String? = "tok", origin: String = "127.0.0.1") =
        FakeExchange(
            "GET", Protocol.PATH_DOWNLOAD_LIST,
            if (value == null) emptyMap() else tokenHeader(value), origin = origin,
        ).also { server.handle(it) }

    private suspend fun getFile(
        server: ServerCore,
        id: String,
        value: String? = "tok",
        origin: String = "127.0.0.1",
        cap: Long = DownloadCatalogue.MAX_FILE_BYTES,
    ) = FakeExchange(
        "GET", Protocol.PATH_DOWNLOAD_FILE,
        if (value == null) emptyMap() else tokenHeader(value),
        params = mapOf("id" to id), origin = origin, maxBinaryResponseBytes = cap,
    ).also { server.handle(it) }

    @Test
    fun `the feature stays off unless all three conditions hold`() = runBlocking {
        val root = dir()
        Files.write(root.resolve("a.bin"), "a".toByteArray())

        val noDir = core(share = null, gate = true, token = "tok", grantByDefault = true)
        val noGate = core(share = root, gate = false, token = "tok", grantByDefault = true)
        val noToken = core(share = root, gate = true, token = null, grantByDefault = true)
        val blankToken = core(share = root, gate = true, token = "  ", grantByDefault = true)
        for (server in listOf(noDir, noGate, noToken, blankToken)) {
            val x = getList(server)
            assertEquals(404, x.status, "a disabled host answered ${x.status}")
            assertEquals(1, x.responses)
            assertTrue(x.text.isEmpty(), "a feature-off answer had a body")
        }
    }

    @Test
    fun `token shape is 400 and a wrong token is 403 with fixed text`() = runBlocking {
        val root = dir()
        Files.write(root.resolve("a.bin"), "a".toByteArray())
        val server = core(share = root, gate = true, token = "tok", grantByDefault = true)

        for (bad in listOf(null, "", " ", "a b", "tok:colon", "x".repeat(65), "a/b")) {
            val x = getList(server, bad)
            assertEquals(400, x.status, "bad token [$bad] answered ${x.status}")
            assertEquals("Invalid download token", x.text)
            if (!bad.isNullOrBlank()) {
                assertFalse(x.text.contains(bad), "the refusal echoed the token")
            }
            assertEquals(1, x.responses)
        }
        val wrong = getList(server, "nope")
        assertEquals(403, wrong.status)
        assertEquals("Forbidden", wrong.text)
        val right = getList(server, "tok")
        assertEquals(200, right.status)
    }

    @Test
    fun `ten wrong tokens throttle the origin and the window is bounded`() = runBlocking {
        val root = dir()
        Files.write(root.resolve("a.bin"), "a".toByteArray())
        val server = core(share = root, gate = true, token = "tok", grantByDefault = true)

        repeat(DownloadFailureLimiter.MAX_FAILURES) {
            assertEquals(403, getList(server, "wrong").status)
        }
        val throttled = getList(server, "tok")
        assertEquals(403, throttled.status, "a throttled origin got in with the right token")
        assertEquals("Forbidden", throttled.text)

        val limiter = DownloadFailureLimiter()
        repeat(DownloadFailureLimiter.MAX_FAILURES) { limiter.record("o", 1_000L) }
        assertTrue(limiter.blocked("o", 1_000L))
        assertFalse(limiter.blocked("o", 1_000L + DownloadFailureLimiter.WINDOW_MS + 1L), "the window never pruned")
        limiter.clear("o")
        assertFalse(limiter.blocked("o", 1_000L))
        repeat(5_000) { limiter.record("origin-$it", 1_000L) }
        assertEquals(DownloadFailureLimiter.CAP, limiter.entryCount(), "the failure map was not bounded")
    }

    @Test
    fun `a valid token clears that origin's failure history`() = runBlocking {
        val root = dir()
        Files.write(root.resolve("a.bin"), "a".toByteArray())
        val server = core(share = root, gate = true, token = "tok", grantByDefault = true)
        repeat(DownloadFailureLimiter.MAX_FAILURES - 1) { getList(server, "wrong") }
        assertEquals(200, getList(server, "tok").status)
        // Nine more wrong tokens after the clear: still below the throttle.
        repeat(DownloadFailureLimiter.MAX_FAILURES - 1) { getList(server, "wrong") }
        assertEquals(200, getList(server, "tok").status, "the correct token inherited stale failures")
    }

    @Test
    fun `an unset delegate is not a grant and deny is a refusal`() = runBlocking {
        val root = dir()
        val bytes = "a".toByteArray()
        Files.write(root.resolve("a.bin"), bytes)
        val id = DownloadCatalogue.idFor("a.bin")

        val unsetOff = core(share = root, gate = true, token = "tok")
        assertEquals(403, getList(unsetOff).status, "an unset delegate published the share")

        val unsetOn = core(share = root, gate = true, token = "tok", grantByDefault = true)
        assertEquals(200, getList(unsetOn).status)

        val deny = core(
            share = root, gate = true, token = "tok", grantByDefault = true,
            delegate = object : ServerDelegate {
                override fun downloadGrant(token: String) = DownloadGrantResult.Deny
            },
        )
        assertEquals(403, getList(deny).status)
        assertEquals(403, getFile(deny, id).status)

        val custom = DownloadFile(id, "custom.bin", 3L, sha(byteArrayOf(1, 2, 3)))
        val allow = core(
            share = root, gate = true, token = "tok",
            delegate = object : ServerDelegate {
                override fun downloadGrant(token: String) = DownloadGrantResult.Allow(
                    DownloadGrant(files = listOf(custom), open = { bytesStream(1, 2, 3) }),
                )
            },
        )
        val listed = getList(allow)
        assertEquals(200, listed.status)
        assertEquals(listOf(custom), WireJson.decode<DownloadListResponse>(listed.text).files)

        val throwing = core(
            share = root, gate = true, token = "tok", grantByDefault = true,
            delegate = object : ServerDelegate {
                override fun downloadGrant(token: String): DownloadGrantResult = error("boom")
            },
        )
        assertEquals(403, getList(throwing).status, "a throwing delegate failed open")
    }

    /** Tiny in-memory stream for custom-grant rows. */
    private fun bytesStream(vararg b: Int) = java.io.ByteArrayInputStream(
        ByteArray(b.size) { i -> b[i].toByte() },
    )

    @Test
    fun `list answers a bounded sorted shape and file answers verified bytes`() = runBlocking {
        val root = dir()
        val one = "one".toByteArray()
        val two = "two!".toByteArray()
        Files.write(root.resolve("a.bin"), one)
        Files.write(root.resolve("b.bin"), two)
        Files.write(root.resolve(".hidden"), "x".toByteArray())

        val served = Collections.synchronizedList(mutableListOf<Triple<String, Long, String>>())
        val server = core(
            share = root, gate = true, token = "tok", grantByDefault = true,
            delegate = object : ServerDelegate {
                override fun onDownloadServed(fileId: String, bytes: Long, origin: String) {
                    served += Triple(fileId, bytes, origin)
                }
            },
        )
        val listExchange = getList(server)
        assertEquals(200, listExchange.status)
        assertEquals(1, listExchange.responses)
        val list = WireJson.decode<DownloadListResponse>(listExchange.text)
        assertEquals(2, list.files.size)
        assertEquals(1, list.omitted)
        assertEquals(list.files.map { it.id }.sorted(), list.files.map { it.id })
        assertEquals("application/octet-stream", list.files.first().fileType)

        val row = list.files.first { it.fileName == "a.bin" }
        val file = getFile(server, row.id)
        assertEquals(200, file.status)
        assertEquals(1, file.responses)
        assertContentEquals(one, file.bytes!!)
        assertEquals(sha(one), file.responseHeaders[Protocol.HEADER_DOWNLOAD_SHA256.lowercase()])
        assertEquals(64, file.responseHeaders[Protocol.HEADER_DOWNLOAD_SHA256.lowercase()]!!.length)
        assertEquals(listOf(Triple(row.id, one.size.toLong(), "127.0.0.1")), served.toList())
    }

    @Test
    fun `bad ids and unknown ids are refused without echoing anything`() = runBlocking {
        val root = dir()
        Files.write(root.resolve("a.bin"), "secret-body".toByteArray())
        val server = core(share = root, gate = true, token = "tok", grantByDefault = true)
        assertEquals(400, getFile(server, "  ").status)
        assertEquals(400, getFile(server, "x".repeat(129)).status)
        val unknown = getFile(server, "MY-TOKEN-MARKER")
        assertEquals(404, unknown.status)
        assertEquals("Not found", unknown.text)
        assertFalse(unknown.text.contains("MY-TOKEN-MARKER"))
        assertFalse(unknown.text.contains("secret-body"))
    }

    @Test
    fun `declared and streamed bodies over the carrier cap are 413`() = runBlocking {
        val root = dir()
        val delegate = object : ServerDelegate {
            override fun downloadGrant(token: String) = DownloadGrantResult.Allow(
                DownloadGrant(
                    files = listOf(
                        DownloadFile("big", "big.bin", DownloadCatalogue.MAX_FILE_BYTES + 1, sha("x".toByteArray())),
                        DownloadFile("small", "small.bin", 8L, sha("12345678".toByteArray())),
                    ),
                    open = { id -> if (id == "small") bytesStream(49, 50, 51, 52, 53, 54, 55, 56) else null },
                ),
            )
        }
        val server = core(share = root, gate = true, token = "tok", delegate = delegate)
        val declared = getFile(server, "big")
        assertEquals(413, declared.status)
        assertEquals("File too large", declared.text)
        assertNull(declared.bytes)

        // A pipe carrier refuses a body past its own 8 MiB-style cap even when
        // the row is within the protocol's 256 MiB cap.
        val capped = getFile(server, "small", cap = 4L)
        assertEquals(413, capped.status)
        assertNull(capped.bytes)
    }

    @Test
    fun `origins are LAN-only unless the relay opt-in is set`() = runBlocking {
        val root = dir()
        Files.write(root.resolve("a.bin"), "a".toByteArray())
        val lan = core(share = root, gate = true, token = "tok", grantByDefault = true)
        for (origin in listOf("", "8.8.8.8", "AA:BB:CC:DD:EE:FF")) {
            val x = getList(lan, origin = origin)
            assertEquals(403, x.status, "a non-LAN origin got in: [$origin]")
            assertEquals("Forbidden", x.text)
            assertEquals(1, x.responses)
        }
        val relayed = core(
            share = root, gate = true, token = "tok", grantByDefault = true, viaRelay = true,
        )
        assertEquals(200, getList(relayed, origin = "AA:BB:CC:DD:EE:FF").status)
        assertEquals(200, getList(relayed, origin = "").status)
    }

    @Test
    fun `the same routes ride a served pipe with the real client`() = runBlocking {
        val root = dir()
        val bytes = "pipe-parity".toByteArray()
        Files.write(root.resolve("note.txt"), bytes)
        Files.write(root.resolve(".hidden"), "not listed".toByteArray())
        val server = ProtocolServer(
            TlsIdentity.generate(), object : ServerDelegate {},
            ServerConfig(
                port = 0, tls = false, destDir = dir(), shareDir = root,
                downloadGate = { true }, downloadToken = { "tok" },
                downloadGrantByDefault = true,
            ),
        )
        val inbox = Channel<PipePair>(Channel.UNLIMITED)
        val identity = TlsIdentity.generate()
        val client = ProtocolClient(identity, links = SimLinkProvider(identity, tls = false, inbox))
        val target = SendTarget("127.0.0.1", 53317, tls = false)
        val jobs = (1..4).map {
            launch(Dispatchers.IO) { server.serve(inbox.receive().serverLink("127.0.0.1")) }
        }
        try {
            val list = client.downloadList(target, "tok", 15_000)
            assertNotNull(list, "piped list never arrived")
            // Decoded by the production client from the route's real wire
            // answer, including the omitted count from the default catalogue.
            assertEquals(1, list.files.size)
            assertEquals(1, list.omitted)
            val row = list.files.single()
            var received: ByteArray? = null
            assertTrue(client.downloadFile(target, "tok", row, { received = it }, 15_000))
            assertContentEquals(bytes, received!!)

            assertNull(client.downloadList(target, "wrong", 15_000))
            var leaked = false
            assertFalse(client.downloadFile(target, "wrong", row, { leaked = true }, 15_000))
            assertFalse(leaked, "a refused download delivered bytes")
        } finally {
            jobs.forEach { it.cancel() }
            client.close()
            server.close()
        }
    }

    @Test
    fun `a pipe body past its eight megabyte cap is refused`() = runBlocking {
        val root = dir()
        val huge = root.resolve("nine.bin")
        RandomAccessFile(huge.toFile(), "rw").use { it.setLength(9L * 1024 * 1024) }
        val server = ProtocolServer(
            TlsIdentity.generate(), object : ServerDelegate {},
            ServerConfig(
                port = 0, tls = false, destDir = dir(), shareDir = root,
                downloadGate = { true }, downloadToken = { "tok" },
                downloadGrantByDefault = true,
            ),
        )
        val inbox = Channel<PipePair>(Channel.UNLIMITED)
        val identity = TlsIdentity.generate()
        val client = ProtocolClient(identity, links = SimLinkProvider(identity, tls = false, inbox))
        val target = SendTarget("127.0.0.1", 53317, tls = false)
        val jobs = (1..2).map {
            launch(Dispatchers.IO) { server.serve(inbox.receive().serverLink("127.0.0.1")) }
        }
        try {
            val row = client.downloadList(target, "tok", 20_000)?.files?.single() ?: fail("no piped row")
            assertEquals(9L * 1024 * 1024, row.size)
            var delivered = false
            assertFalse(client.downloadFile(target, "tok", row, { delivered = true }, 20_000))
            assertFalse(delivered, "a pipe buffered a body over its cap")
        } finally {
            jobs.forEach { it.cancel() }
            client.close()
            server.close()
        }
    }
}
