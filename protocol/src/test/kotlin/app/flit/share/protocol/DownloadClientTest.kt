package app.flit.share.protocol

import app.flit.share.protocol.Protocol
import app.flit.share.protocol.client.Link
import app.flit.share.protocol.client.LinkProvider
import app.flit.share.protocol.client.ProtocolClient
import app.flit.share.protocol.client.SendTarget
import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.model.DownloadListResponse
import app.flit.share.protocol.model.WireJson
import app.flit.share.protocol.tls.TlsIdentity
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The client never hands a caller-owned destination unverified bytes: a
 * refusal is null/false, and a body must agree with both the catalogue digest
 * and the host's response header. A declared TLS pin is checked before the
 * request head is written.
 */
class DownloadClientTest {

    /** Canned HTTP answer with a capture of every byte the client wrote. */
    private class CannedLink(
        status: Int,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        override val peerCertificate: X509Certificate? = null,
    ) : Link {
        private val answer = ByteArrayOutputStream().apply {
            write("HTTP/1.1 $status Canned\r\n".toByteArray(Charsets.US_ASCII))
            headers.forEach { (k, v) -> write("$k: $v\r\n".toByteArray(Charsets.US_ASCII)) }
            write("Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
            write(body)
        }.toByteArray()

        override val input: InputStream = ByteArrayInputStream(answer)
        val written = ByteArrayOutputStream()
        override val output: OutputStream get() = written
        override fun close() {}
    }

    private fun provider(make: () -> CannedLink) = object : LinkProvider {
        var last: CannedLink? = null
        override suspend fun connect(host: String, port: Int, tls: Boolean, timeoutMs: Int): Link =
            make().also { last = it }
    }

    private fun client(links: LinkProvider) = ProtocolClient(TlsIdentity.generate(), links)

    private fun target(tls: Boolean = false, fp: String? = null) =
        SendTarget("127.0.0.1", 53317, tls = tls, expectServerFp = fp)

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun row(bytes: ByteArray) = DownloadFile(
        id = "abc123", fileName = "hello.bin", size = bytes.size.toLong(), sha256 = sha(bytes),
    )

    @Test
    fun `a decoded list is returned and every refusal is null`() = runBlocking {
        val bytes = "hello".toByteArray()
        val good = DownloadListResponse(listOf(row(bytes)), omitted = 2)
        val answer = WireJson.encode(good).toByteArray(Charsets.UTF_8)
        val links = provider { CannedLink(200, answer) }
        val cli = client(links)
        try {
            val list = cli.downloadList(target(), "tok")
            assertNotNull(list)
            assertEquals(good, list)
            val request = String(links.last!!.written.toByteArray(), Charsets.US_ASCII)
            assertTrue(request.startsWith("GET ${Protocol.PATH_DOWNLOAD_LIST} HTTP/1.1"))
            assertTrue(request.contains("X-Flit-Download-Token: tok\r\n"))
        } finally {
            cli.close()
        }

        for (status in listOf(400, 403, 404)) {
            val refused = provider { CannedLink(status, "Forbidden".toByteArray(Charsets.UTF_8)) }
            val c = client(refused)
            assertNull(c.downloadList(target(), "tok"), "status $status was not a refusal")
            c.close()
        }
        val malformed = provider { CannedLink(200, "not json".toByteArray(Charsets.UTF_8)) }
        val c = client(malformed)
        assertNull(c.downloadList(target(), "tok"))
        c.close()
    }

    @Test
    fun `the list wire shape has exactly files and omitted on both sides`() = runBlocking {
        val bytes = "hello".toByteArray()
        val response = DownloadListResponse(listOf(row(bytes)), omitted = 3)
        val wire = WireJson.encode(response)
        assertFalse(wire.contains("expiresAtMs"), "an unenforced expiry was advertised: $wire")
        assertEquals(response, WireJson.decode<DownloadListResponse>(wire))

        val links = provider { CannedLink(200, wire.toByteArray(Charsets.UTF_8)) }
        val cli = client(links)
        try {
            assertEquals(response, cli.downloadList(target(), "tok"))
        } finally {
            cli.close()
        }
    }

    @Test
    fun `file bytes are delivered only when both digests agree`() = runBlocking {
        val bytes = "hello world".toByteArray()
        val file = row(bytes)

        suspend fun fetch(header: String?, declared: String, status: Int = 200): Pair<Boolean, ByteArray?> {
            val headers = if (header == null) emptyMap() else mapOf(Protocol.HEADER_DOWNLOAD_SHA256 to header)
            val links = provider { CannedLink(status, bytes, headers) }
            val cli = client(links)
            var received: ByteArray? = null
            val ok = cli.downloadFile(target(), "tok", file.copy(sha256 = declared), { received = it })
            cli.close()
            return ok to received
        }

        val match = fetch(sha(bytes), sha(bytes))
        assertTrue(match.first)
        assertContentEquals(bytes, match.second!!)

        val headerWrong = fetch(sha("other".toByteArray()), sha(bytes))
        assertFalse(headerWrong.first)
        assertNull(headerWrong.second, "a bad header still delivered bytes")

        val rowWrong = fetch(sha(bytes), sha("other".toByteArray()))
        assertFalse(rowWrong.first)
        assertNull(rowWrong.second, "a bad catalogue digest still delivered bytes")

        val noHeader = fetch(null, sha(bytes))
        assertFalse(noHeader.first)
        assertNull(noHeader.second)

        val malformedHeader = fetch("abc", sha(bytes))
        assertFalse(malformedHeader.first)
        assertNull(malformedHeader.second)

        val refused = fetch(sha(bytes), sha(bytes), status = 403)
        assertFalse(refused.first)
        assertNull(refused.second)
    }

    @Test
    fun `the declared TLS pin is checked before any request byte`() = runBlocking {
        val host = TlsIdentity.generate()
        val impostor = TlsIdentity.generate()
        val bytes = "hello".toByteArray()
        val answer = WireJson.encode(DownloadListResponse(listOf(row(bytes)))).toByteArray(Charsets.UTF_8)

        val wrong = provider { CannedLink(200, answer, peerCertificate = impostor.certificate) }
        val pinned = target(tls = true, fp = host.fingerprint)
        val c1 = client(wrong)
        assertNull(c1.downloadList(pinned, "tok"))
        assertEquals(0, wrong.last!!.written.size(), "a request was written to a mismatched peer")
        c1.close()

        val absent = provider { CannedLink(200, answer, peerCertificate = null) }
        val c2 = client(absent)
        assertNull(c2.downloadList(pinned, "tok"))
        assertEquals(0, absent.last!!.written.size())
        c2.close()

        val fileProvider = provider { CannedLink(200, bytes, mapOf(Protocol.HEADER_DOWNLOAD_SHA256 to sha(bytes)), impostor.certificate) }
        val c3 = client(fileProvider)
        var leaked = false
        assertFalse(c3.downloadFile(pinned, "tok", row(bytes), { leaked = true }))
        assertFalse(leaked)
        assertEquals(0, fileProvider.last!!.written.size())
        c3.close()

        val correct = provider { CannedLink(200, answer, peerCertificate = host.certificate) }
        val c4 = client(correct)
        assertNotNull(c4.downloadList(pinned, "tok"), "the matching pin refused a real peer")
        assertTrue(correct.last!!.written.size() > 0)
        c4.close()
    }
}
