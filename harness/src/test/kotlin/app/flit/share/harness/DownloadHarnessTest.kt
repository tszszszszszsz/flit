package app.flit.share.harness

import app.flit.share.DownloadToken
import app.flit.share.protocol.Protocol
import app.flit.share.protocol.client.PeerHttpClient
import app.flit.share.protocol.client.ProtocolClient
import app.flit.share.protocol.client.SendTarget
import app.flit.share.protocol.client.TlsLink
import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.server.DownloadCatalogue
import app.flit.share.protocol.server.ProtocolServer
import app.flit.share.protocol.server.ServerConfig
import app.flit.share.protocol.tls.TlsIdentity
import app.flit.share.protocol.transport.PipePair
import app.flit.share.protocol.transport.SimLinkProvider
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.Random
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Slice 1 end-to-end on the JVM with the same endpoints the CLI drives:
 * a download host over the in-memory pipe carrier (TLS inside the pipe) and
 * a real TLS listener on port 0. Both walks list first, then fetch by id and
 * check the bytes hash-exact. The refusals — wrong token, off gate, symlink
 * row, wrong pin — are asserted on the wire, not in a lookalike codec.
 */
class DownloadHarnessTest {

    private fun <T> withTempDir(prefix: String, block: (Path) -> T): T {
        val dir = Files.createTempDirectory(prefix)
        try {
            return block(dir)
        } finally {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    /** A host served through `ProtocolServer.serve(link)` — the pipe door B uses. */
    private class PipeDownloadHost(
        val shareDir: Path,
        val token: String,
        val gate: () -> Boolean = { true },
    ) : AutoCloseable {
        val identity = TlsIdentity.generate()
        val inbox = Channel<PipePair>(Channel.UNLIMITED)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            val dest = Files.createTempDirectory("download-pipe-dest")
            val server = ProtocolServer(
                identity,
                ConsoleDelegate(identity, destDir = dest),
                ServerConfig(
                    alias = "download-pipe-host", port = 0, tls = false, destDir = dest,
                    shareDir = shareDir, downloadGate = gate, downloadToken = { token },
                    downloadGrantByDefault = true,
                ),
            )
            scope.launch {
                while (isActive) {
                    val pipe = inbox.receive()
                    launch(Dispatchers.IO) {
                        runCatching {
                            server.serve(TlsLink(pipe.serverLink("127.0.0.1"), identity, clientMode = false))
                        }
                    }
                }
            }
        }

        override fun close() = scope.cancel()
    }

    private fun sha(payload: ByteArray): String =
        ProtocolClient.sha256Hex { ByteArrayInputStream(payload) }

    @Test
    fun `two in-process nodes list then fetch hash-exact while refusals and symlinks stay out`() =
        withTempDir("download-pipe-") { root -> runBlocking {
            val shareDir = root.resolve("share").also { Files.createDirectories(it) }
            val outside = root.resolve("outside").also { Files.createDirectories(it) }
            val payload = ByteArray(96 * 1024).also { Random(7).nextBytes(it) }
            shareDir.resolve("payload.bin").writeBytes(payload)
            outside.resolve("secret.txt").writeBytes("secret".toByteArray())
            Files.createSymbolicLink(shareDir.resolve("leak.txt"), outside.resolve("secret.txt"))

            val token = DownloadToken.mint()
            val host = PipeDownloadHost(shareDir, token)
            try {
                val clientId = TlsIdentity.generate()
                val target = SendTarget("127.0.0.1", 53_317, tls = true)
                ProtocolClient(clientId, links = SimLinkProvider(clientId, true, host.inbox)).use { cli ->
                    val list = cli.downloadList(target, token)
                    assertNotNull(list, "pipe list was refused")
                    val row = list.files.singleOrNull { it.fileName == "payload.bin" }
                    assertNotNull(row, "payload row missing: ${list.files.map { it.fileName }}")
                    assertEquals(DownloadCatalogue.idFor("payload.bin"), row.id)
                    assertEquals(payload.size.toLong(), row.size)
                    assertEquals(sha(payload), row.sha256)
                    assertFalse(list.files.any { it.fileName == "leak.txt" }, "symlink escaped into the list")

                    val fetched = mutableListOf<ByteArray>()
                    assertTrue(
                        cli.downloadFile(target, token, row, onBytes = { fetched += it.copyOf() }),
                        "pipe file fetch was refused",
                    )
                    assertEquals(1, fetched.size)
                    assertContentEquals(payload, fetched.single())
                    assertEquals(sha(payload), sha(fetched.single()))

                    // A wrong but well-shaped token is refused, not echoed.
                    assertNull(cli.downloadList(target, "wrong-but-shaped"), "wrong token was accepted")
                }
            } finally {
                host.close()
            }
        } }

    @Test
    fun `real TLS on port 0 serves a hash-exact file and refuses gate off pin mismatch and wrong token`() =
        withTempDir("download-tls-") { root -> runBlocking {
            val shareDir = root.resolve("share").also { Files.createDirectories(it) }
            val payload = ByteArray(128 * 1024).also { Random(11).nextBytes(it) }
            shareDir.resolve("report.bin").writeBytes(payload)
            val token = DownloadToken.mint()
            val identity = TlsIdentity.generate()
            val clientId = TlsIdentity.generate()
            val dest = root.resolve("dest").also { Files.createDirectories(it) }

            val server = ProtocolServer(
                identity,
                ConsoleDelegate(identity, destDir = dest),
                ServerConfig(
                    alias = "download-tls-host", port = 0, tls = true, destDir = dest,
                    shareDir = shareDir, downloadGate = { true }, downloadToken = { token },
                    downloadGrantByDefault = true,
                ),
            )
            val gatedOff = ProtocolServer(
                identity,
                ConsoleDelegate(identity, destDir = dest),
                ServerConfig(
                    alias = "download-gated-off", port = 0, tls = true, destDir = dest,
                    shareDir = shareDir, downloadGate = { false }, downloadToken = { token },
                    downloadGrantByDefault = true,
                ),
            )
            server.start()
            gatedOff.start()
            try {
                val pinned = SendTarget(
                    "127.0.0.1", server.port, tls = true, expectServerFp = identity.fingerprint,
                )
                ProtocolClient(clientId).use { cli ->
                    val list = cli.downloadList(pinned, token)
                    assertNotNull(list, "TLS list with a valid pin was refused")
                    val row: DownloadFile = list.files.single { it.fileName == "report.bin" }
                    val got = mutableListOf<ByteArray>()
                    assertTrue(
                        cli.downloadFile(pinned, token, row, onBytes = { got += it.copyOf() }),
                        "TLS file fetch with a valid pin was refused",
                    )
                    assertContentEquals(payload, got.single())
                    assertEquals(row.sha256, sha(got.single()))

                    // The pin travels on SendTarget: the handshake fails before
                    // the first request byte, so no list can be decoded.
                    val wrongPin = cli.downloadList(
                        pinned.copy(expectServerFp = "A".repeat(64)), token,
                    )
                    assertNull(wrongPin, "a wrong TLS pin must not yield a list")
                }

                // Raw wire assertions for the statuses the client hides behind null.
                PeerHttpClient(clientId).use { http ->
                    val named = mapOf(Protocol.HEADER_DOWNLOAD_TOKEN to token)
                    val list = http.exchange(
                        "GET", "127.0.0.1", server.port, true, Protocol.PATH_DOWNLOAD_LIST,
                        headers = named, timeoutMs = 5_000, expectServerFp = identity.fingerprint,
                    )
                    assertEquals(200, list.status, "raw list answered ${list.status}")

                    val file = http.exchange(
                        "GET", "127.0.0.1", server.port, true,
                        "${Protocol.PATH_DOWNLOAD_FILE}?id=${DownloadCatalogue.idFor("report.bin")}",
                        headers = named, timeoutMs = 10_000, expectServerFp = identity.fingerprint,
                    )
                    assertEquals(200, file.status)
                    assertEquals(sha(payload), file.headers[Protocol.HEADER_DOWNLOAD_SHA256.lowercase()])
                    assertContentEquals(payload, file.body)

                    val badToken = http.exchange(
                        "GET", "127.0.0.1", server.port, true, Protocol.PATH_DOWNLOAD_LIST,
                        headers = mapOf(Protocol.HEADER_DOWNLOAD_TOKEN to "wrong-but-shaped"),
                        timeoutMs = 5_000, expectServerFp = identity.fingerprint,
                    )
                    assertEquals(403, badToken.status, "wrong token answered ${badToken.status}")
                    assertFalse(badToken.text().contains(token), "refusal echoed the token")

                    val missingToken = http.exchange(
                        "GET", "127.0.0.1", server.port, true, Protocol.PATH_DOWNLOAD_LIST,
                        timeoutMs = 5_000, expectServerFp = identity.fingerprint,
                    )
                    assertEquals(400, missingToken.status)

                    val off = http.exchange(
                        "GET", "127.0.0.1", gatedOff.port, true, Protocol.PATH_DOWNLOAD_LIST,
                        headers = named, timeoutMs = 5_000, expectServerFp = identity.fingerprint,
                    )
                    assertEquals(404, off.status, "gate-off answered ${off.status}")
                }
            } finally {
                gatedOff.close()
                server.close()
            }
        } }
}
