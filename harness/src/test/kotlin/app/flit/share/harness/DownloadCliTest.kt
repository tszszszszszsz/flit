package app.flit.share.harness

import app.flit.share.DownloadCode
import app.flit.share.DownloadToken
import app.flit.share.protocol.Protocol
import app.flit.share.protocol.client.ProtocolClient
import app.flit.share.protocol.client.SendTarget
import app.flit.share.protocol.relay.RelayCore
import app.flit.share.protocol.server.ProtocolServer
import app.flit.share.protocol.server.ServerConfig
import app.flit.share.protocol.tls.TlsIdentity
import app.flit.share.protocol.transport.PipePair
import app.flit.share.protocol.transport.SimLinkProvider
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.io.path.writeBytes
import kotlin.test.Test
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
 * Pure CLI seams plus one real wire refusal: the new flags parse through the
 * existing value-flag parser, argument errors return 2, a gate-off host yields
 * 3, weak tokens and unpinned peers are refused locally, and help names all
 * three commands. No token value ever appears in help, errors or logs.
 */
class DownloadCliTest {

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

    private fun captureStdout(block: () -> Unit): String {
        val previous = System.out
        val bytes = ByteArrayOutputStream()
        System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setOut(previous)
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun captureStderr(block: () -> Unit): String {
        val previous = System.err
        val bytes = ByteArrayOutputStream()
        System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setErr(previous)
        }
        return bytes.toString(Charsets.UTF_8)
    }

    /** Gate-off in-process host; one exchange per pipe, exactly as `serve(link)` does. */
    private class PipeHost(val shareDir: Path, val token: String, val gate: () -> Boolean) : AutoCloseable {
        val identity = TlsIdentity.generate()
        val inbox = Channel<PipePair>(Channel.UNLIMITED)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            val dest = Files.createTempDirectory("download-cli-dest")
            val server = ProtocolServer(
                identity,
                ConsoleDelegate(identity, destDir = dest),
                ServerConfig(
                    alias = "cli-test-host", port = 0, tls = false, destDir = dest,
                    shareDir = shareDir, downloadGate = gate, downloadToken = { token },
                    downloadGrantByDefault = true,
                ),
            )
            scope.launch {
                while (isActive) {
                    val pipe = inbox.receive()
                    launch(Dispatchers.IO) {
                        runCatching {
                            server.serve(
                                app.flit.share.protocol.client.TlsLink(
                                    pipe.serverLink("127.0.0.1"), identity, clientMode = false,
                                ),
                            )
                        }
                    }
                }
            }
        }

        override fun close() = scope.cancel()
    }

    @Test
    fun `host list and get flags parse through the existing value-flag parser`() {
        val host = ParsedArgs(
            arrayOf("host", "--dir", "shared", "--port", "7777", "--token", "tok", "--http", "--hidden", "--alias", "desk"),
        )
        assertEquals("shared", host.opt("--dir"))
        assertEquals(7777, DownloadCli.hostPort(host))
        assertEquals("tok", host.opt("--token"))
        assertTrue(host.has("--http"))
        assertTrue(host.has("--hidden"))
        assertEquals("desk", host.opt("--alias"))
        assertEquals(listOf("host"), host.positional)

        val pin = "A".repeat(64)
        val list = ParsedArgs(
            arrayOf("list", "10.0.0.7:7777", "--token", "tok", "--host-fp", pin, "--wait", "3"),
        )
        assertEquals("10.0.0.7:7777", DownloadCli.targetArg(list))
        assertEquals(3, list.optInt("--wait", 8))
        assertEquals(pin, DownloadCli.pinValue(list))
        assertNull(DownloadCli.pinProblem(list))

        val get = ParsedArgs(
            arrayOf(
                "get", "10.0.0.7:7777", "--token", "tok", "--dest", "out", "--host-fp", pin,
                "--id", "aaa", "--id", "bbb", "--all", "--parallel", "99",
            ),
        )
        assertEquals("out", get.opt("--dest"))
        assertEquals(4, DownloadCli.parallelLimit(get), "out-of-range --parallel must clamp to 4")
        assertEquals(1, DownloadCli.parallelLimit(ParsedArgs(arrayOf("get", "--parallel", "0"))))
        assertEquals(listOf("aaa", "bbb"), get.opts("--id"))
        assertTrue(get.has("--all"))
        assertEquals(pin, DownloadCli.pinValue(get))
        assertEquals("use --id or --all, not both", DownloadCli.selectionProblem(get))

        assertEquals(Protocol.DEFAULT_PORT, DownloadCli.hostPort(ParsedArgs(arrayOf("host"))))
        assertEquals(4, DownloadCli.parallelLimit(ParsedArgs(arrayOf("get"))))
        assertNull(DownloadCli.lanProblem("10.0.0.7"))
        assertNull(DownloadCli.lanProblem("127.0.0.1"))
        assertNotNull(DownloadCli.lanProblem("8.8.8.8"))
        assertNotNull(DownloadCli.lanProblem("relay.example.org"))
        for (flag in listOf(
            "--dir", "--port", "--host", "--token", "--alias", "--dest", "--wait",
            "--parallel", "--host-fp", "--id",
        )) {
            assertTrue(ParsedArgs.VALUE_FLAGS.contains(flag), "download flag missing from VALUE_FLAGS: $flag")
        }
    }

    @Test
    fun `weak tokens missing pins and HTTP combinations are value-free bad arguments`() {
        val minted = DownloadToken.mint()
        assertTrue(RelayCore.isStrongToken(minted))
        assertTrue(DownloadToken.valid(minted))
        assertNull(DownloadCli.tokenProblem(ParsedArgs(arrayOf("list", "10.0.0.1", "--token", minted))))

        for (weak in listOf("a", "1", "aaaaaaaaaaaa", "!!!!!!!!!!!!!!!!!!!!!!")) {
            assertFalse(RelayCore.isStrongToken(weak), "weak token judged strong: $weak")
            val args = ParsedArgs(arrayOf("list", "10.0.0.1", "--token", weak))
            val problem = DownloadCli.tokenProblem(args)
            assertNotNull(problem)
            assertEquals("bad --token (a strong download token is required)", problem)
        }

        val pin = "A".repeat(64)
        val noPin = ParsedArgs(arrayOf("list", "10.0.0.1", "--token", minted))
        val plain = ParsedArgs(arrayOf("list", "10.0.0.1", "--token", minted, "--host-fp", pin, "--http"))
        val noSelection = ParsedArgs(arrayOf("get", "10.0.0.1", "--token", minted, "--host-fp", pin, "--dest", "out"))
        val text = captureStderr {
            assertEquals(DownloadCli.EXIT_BAD_ARGS, runBlocking { DownloadCli.list(noPin) })
            assertEquals(DownloadCli.EXIT_BAD_ARGS, runBlocking { DownloadCli.list(plain) })
            assertEquals(DownloadCli.EXIT_BAD_ARGS, runBlocking { DownloadCli.get(noSelection) })
            assertEquals(
                DownloadCli.EXIT_BAD_ARGS,
                runBlocking { DownloadCli.get(ParsedArgs(arrayOf("get", "10.0.0.1", "--token", minted))) },
            )
        }
        assertFalse(text.contains(minted), "a bad-arguments error echoed the token")
        assertTrue(text.contains("--host-fp"))
        assertTrue(text.contains("--http"))
        assertTrue(text.contains("--id") || text.contains("--all"))
    }

    @Test
    fun `a pasted DownloadCode supplies both the pin and the token`() {
        val token = DownloadToken.mint()
        val pin = "A".repeat(64)
        val code = DownloadCode("10.0.0.7", 53_317, true, pin, token, "desk")
        val args = ParsedArgs(arrayOf("get", code.uri(), "--dest", "out", "--all"))
        assertEquals(code, DownloadCli.downloadCode(args))
        assertEquals(pin, DownloadCli.pinValue(args))
        assertEquals(token, DownloadCli.tokenValue(args))
        assertNull(DownloadCli.pinProblem(args))
        assertNull(DownloadCli.tokenProblem(args))
        assertNull(DownloadCli.lanProblem("10.0.0.7"))
    }

    @Test
    fun `a weak token is minted over loopback but refused on a LAN bind`() {
        val loopback = DownloadCli.hostToken(ParsedArgs(arrayOf("host", "--host", "127.0.0.1", "--token", "a")))
        assertNotNull(loopback)
        assertEquals(DownloadToken.CHARS, loopback.length)
        assertTrue(DownloadToken.valid(loopback))
        assertFalse(loopback == "a")

        val stderr = captureStderr {
            assertNull(DownloadCli.hostToken(ParsedArgs(arrayOf("host", "--token", "a"))))
        }
        assertTrue(stderr.contains("weak-token"))
        assertFalse(stderr.contains("token a"), "the weak value was echoed")
    }

    @Test
    fun `batch caps and landing names are enforced before any file request`() {
        fun row(n: Int, size: Long = 1L) = app.flit.share.protocol.model.DownloadFile(
            id = n.toString().padStart(32, '0'),
            fileName = "f$n.bin",
            size = size,
            sha256 = "0".repeat(64),
        )
        val many = (0 until DownloadCli.MAX_BATCH_FILES + 1).map { row(it) }
        assertEquals("batch exceeds the file cap", DownloadCli.batchProblem(many, emptyList(), true))
        assertEquals(17, DownloadCli.selectFiles(many, emptyList(), true).size)

        val huge = listOf(row(1, DownloadCli.MAX_BATCH_BYTES + 1))
        assertEquals("batch exceeds the byte cap", DownloadCli.batchProblem(huge, listOf(huge.single().id), false))
        val one = listOf(row(2))
        assertNull(DownloadCli.batchProblem(one, listOf(one.single().id), false))
        assertEquals("unknown file id", DownloadCli.batchProblem(one, listOf("f".repeat(32)), false))

        for (name in listOf("ok.bin", "C:\\secret", "..", "CON", "bad\u0001name", "x".repeat(256))) {
            if (name == "ok.bin") assertNotNull(DownloadCli.downloadLandingName(name))
            else assertNull(DownloadCli.downloadLandingName(name), "unsafe landing name accepted: $name")
        }
        assertEquals(16, DownloadCli.MAX_BATCH_FILES)
        assertEquals(512L * 1024 * 1024, DownloadCli.MAX_BATCH_BYTES)
        val pinned = SendTarget("127.0.0.1", 1, tls = true, expectServerFp = "A".repeat(64))
        assertEquals("no TLS pin: token not sent", DownloadCli.unpinnedProblem(pinned.copy(expectServerFp = null)))
        assertNull(DownloadCli.unpinnedProblem(pinned))
    }

    @Test
    fun `a wire refusal returns the download-failure exit code without echoing the token`() =
        withTempDir("cli-refusal-") { root ->
            val shareDir = root.resolve("share").also { Files.createDirectories(it) }
            shareDir.resolve("secret.bin").writeBytes(byteArrayOf(1, 2, 3))
            val token = DownloadToken.mint()
            val host = PipeHost(shareDir, token, gate = { false }) // feature off → 404
            try {
                val clientId = TlsIdentity.generate()
                val errors = mutableListOf<String>()
                val rows = mutableListOf<String>()
                val pin = host.identity.fingerprint
                val code = runBlocking {
                    ProtocolClient(clientId, links = SimLinkProvider(clientId, true, host.inbox)).use { cli ->
                        DownloadCli.fetchList(
                            cli,
                            SendTarget("127.0.0.1", 1, tls = true, expectServerFp = pin),
                            token,
                            { rows += it },
                            { errors += it },
                        )
                    }
                }
                assertEquals(DownloadCli.EXIT_DOWNLOAD_FAILED, code)
                assertTrue(rows.isEmpty())
                assertEquals(1, errors.size)
                assertTrue(errors.single().contains("refused"))
                assertFalse(errors.joinToString(" ").contains(token))

                // No pin: the local guard stops before a request byte, too.
                val unpinned = mutableListOf<String>()
                val guarded = runBlocking {
                    ProtocolClient(clientId, links = SimLinkProvider(clientId, true, host.inbox)).use { cli ->
                        DownloadCli.fetchList(
                            cli, SendTarget("127.0.0.1", 1, tls = true), token,
                            { }, { unpinned += it },
                        )
                    }
                }
                assertEquals(DownloadCli.EXIT_DOWNLOAD_FAILED, guarded)
                assertTrue(unpinned.single().contains("pin"))
            } finally {
                host.close()
            }
        }

    @Test
    fun `help names host list and get without printing a token value`() {
        val harness = captureStdout { usage() }
        val detailed = DownloadCli.usage()
        for (command in listOf("host", "list", "get")) {
            assertTrue(harness.contains(command), "top-level help omitted $command")
            assertTrue(detailed.contains(command), "download help omitted $command")
        }
        assertTrue(harness.contains("--host-fp"))
        assertTrue(detailed.contains("--id"))
        assertTrue(detailed.contains("--all"))
        assertFalse(detailed.contains(DownloadToken.mint()))
    }
}
