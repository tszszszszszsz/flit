package app.flit.share.harness.shell

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure tests for the parcel shell surface. The only action seam is an in-memory
 * argv recorder: no socket, network, identity file or console is touched. Every
 * sink is captured so a secret, a full pin, a version claim or an ESC byte would
 * be visible to a leak assertion.
 */
class ShellParcelCommandsTest {

    private class Sinks {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        fun io(): ReplIo = ReplIo(
            readLine = { null },
            out = { out.add(it) },
            err = { err.add(it) },
        )
        fun joined(): String = (out + err).joinToString("\n")
    }

    private class Caller(private val result: Int = 0, private val throws: Boolean = false) {
        var calls = 0
        var argv: List<String>? = null
        val call: (List<String>) -> Int = { args ->
            calls++
            argv = args
            if (throws) throw IllegalStateException("leaked-secret-$result") else result
        }
    }

    private companion object {
        const val FP = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        const val SECRET = "camera-token-7-secret"
        const val VERSION = "0.3.1"

        fun assertClean(text: String, vararg secrets: String) {
            assertFalse(text.any { it == '\u001B' }, "ESC byte in output")
            assertFalse(text.any { it.isISOControl() && it != '\n' && it != '\t' }, "control byte in output")
            assertFalse(Regex("\\d+\\.\\d+").containsMatchIn(text), "version-like claim in output")
            assertFalse(text.contains(Regex("[0-9A-Fa-f]{64,}")), "full pin in output")
            for (secret in secrets) {
                if (secret.length >= 4) assertFalse(text.contains(secret), "secret in output: $secret")
            }
        }
    }

    @Test
    fun commandsAreExactlyEncodeAndDecodeWithCleanCopyOnlyHelp() {
        val specs = ShellParcelCommands.commands()
        assertEquals(listOf("encode", "decode"), specs.map { it.name })
        assertTrue(specs.all { it.group == "Carry" })
        assertTrue(specs.all { it.available })
        assertTrue(specs.all { it.aliases.isEmpty() })
        specs.forEach { spec ->
            val text = spec.helpLine + spec.detail
            assertTrue(text.isNotBlank())
            assertClean(text)
            assertTrue(text.contains("copy-only", ignoreCase = true))
            assertTrue(text.contains("pre-created", ignoreCase = true))
            assertFalse(text.contains("rekey", ignoreCase = true))
        }
        assertFalse(specs.first { it.name == "encode" }.detail.contains("auto-send", ignoreCase = true))
    }

    @Test
    fun encodeBuildsCanonicalArgvAndPrintsOnlyFixedCopyGuidance() {
        val sinks = Sinks()
        val caller = Caller()
        val status = ShellParcelCommands.dispatch(
            listOf(
                "encode", "/tmp/photo-$VERSION.jpg", "--dir", "/tmp/frames",
                "--to", FP, "--cert", "/tmp/$SECRET.pem",
            ),
            sinks.io(), Theme.PLAIN, caller.call,
        )
        assertEquals(0, status)
        assertEquals(1, caller.calls)
        assertEquals(
            listOf("parcel", "encode", "/tmp/photo-$VERSION.jpg", "--dir", "/tmp/frames", "--to", FP, "--cert", "/tmp/$SECRET.pem"),
            caller.argv,
        )
        val text = sinks.joined()
        assertTrue(text.contains("camera handoff is copy-only"))
        assertTrue(text.contains("no auto-send, no auto-open and no download"))
        assertClean(text, FP, SECRET, VERSION)
    }

    @Test
    fun encodeAcceptsGroupTokenAndEqualsFormsAndIgnoresUnknownFlags() {
        val caller = Caller()
        val sinks = Sinks()
        val status = ShellParcelCommands.dispatch(
            listOf(
                "parcel", "encode", "photo", "--dir=frames", "--to=$FP",
                "--cert=cert.pem", "--yes", "--send", "--open", "--download",
            ),
            sinks.io(), Theme.PLAIN, caller.call,
        )
        assertEquals(0, status)
        assertEquals(1, caller.calls)
        assertEquals(
            listOf("parcel", "encode", "photo", "--dir", "frames", "--to", FP, "--cert", "cert.pem"),
            caller.argv,
        )
        // An ignored flag is never forwarded as an action of any kind.
        assertFalse(caller.argv!!.any { it in setOf("--send", "--open", "--download", "--yes") })
        assertClean(sinks.joined(), FP)
    }

    @Test
    fun decodeBuildsCanonicalArgvAndNeverOpensOrDownloadsAnything() {
        val caller = Caller()
        val sinks = Sinks()
        val status = ShellParcelCommands.dispatch(
            listOf("decode", "--dir", "captured", "--out", "opened.bin"),
            sinks.io(), Theme.PLAIN, caller.call,
        )
        assertEquals(0, status)
        assertEquals(1, caller.calls)
        assertEquals(
            listOf("parcel", "decode", "--dir", "captured", "--out", "opened.bin"),
            caller.argv,
        )
        val text = sinks.joined()
        assertTrue(text.contains("frame handoff is copy-only"))
        assertTrue(text.contains("no auto-send, no auto-open and no download"))
        assertClean(text, FP, SECRET, VERSION)
    }

    @Test
    fun badArgumentsRefuseWithFixedBodiesAndNeverCallTheSeam() {
        val refusals = listOf(
            emptyList<String>() to "unknown parcel command",
            listOf("rekey", "--dir", "d") to "unknown parcel command",
            listOf("encode", "--dir", "d", "--to", FP, "--cert", "c") to "parcel encode needs a file",
            listOf("encode", "photo", "--to", FP, "--cert", "c") to "frame directory required",
            listOf("encode", "photo", "--dir", "d", "--cert", "c") to "recipient fingerprint required",
            listOf("encode", "photo", "--dir", "d", "--to", FP) to "recipient certificate required",
            listOf("decode", "--dir", "d") to "output path required",
            listOf("decode", "--out", "o") to "frame directory required",
            listOf("decode", "--dir", "d", "--out", "o", "stray") to "invalid parcel option",
            listOf("encode", "photo", "--dir") to "invalid parcel option",
            listOf("encode", "photo", "--dir=", "--to", FP, "--cert", "c") to "invalid parcel value",
            listOf("encode", "photo-\u001B", "--dir", "d", "--to", FP, "--cert", "c") to "invalid parcel value",
        )
        for ((tokens, body) in refusals) {
            val sinks = Sinks()
            val caller = Caller()
            val status = ShellParcelCommands.dispatch(tokens, sinks.io(), Theme.PLAIN, caller.call)
            assertEquals(2, status, "tokens: $tokens")
            assertEquals(0, caller.calls, "seam reached on refusal: $tokens")
            assertNull(caller.argv)
            assertEquals(body, sinks.err.joinToString("\n"))
            assertTrue(sinks.out.isEmpty())
            assertClean(sinks.joined(), FP, SECRET, VERSION)
        }
    }

    @Test
    fun argvHelpersArePureAndFailClosed() {
        val goodEncode = listOf("encode", "photo", "--dir", "d", "--to", FP, "--cert", "c")
        assertEquals(
            listOf("parcel", "encode", "photo", "--dir", "d", "--to", FP, "--cert", "c"),
            ShellParcelCommands.encodeArgv(goodEncode),
        )
        assertNull(ShellParcelCommands.decodeArgv(goodEncode))
        assertEquals(
            listOf("parcel", "decode", "--dir", "d", "--out", "o"),
            ShellParcelCommands.decodeArgv(listOf("decode", "--dir", "d", "--out", "o")),
        )
        assertNull(ShellParcelCommands.encodeArgv(listOf("decode", "--dir", "d", "--out", "o")))
        assertNull(ShellParcelCommands.encodeArgv(emptyList()))
        assertNull(ShellParcelCommands.decodeArgv(listOf("decode", "--dir", "d")))
    }

    @Test
    fun stagingDirectoryIsNeverPreCreatedByTheShell() {
        val parent: Path = Files.createTempDirectory("flit-parcel-shell")
        try {
            val stage = parent.resolve("stage")
            assertTrue(Files.notExists(stage))
            val encodeCaller = Caller()
            val encodeStatus = ShellParcelCommands.dispatch(
                listOf("encode", "photo", "--dir", stage.toString(), "--to", FP, "--cert", "cert.pem"),
                Sinks().io(), Theme.PLAIN, encodeCaller.call,
            )
            assertEquals(0, encodeStatus)
            assertTrue(Files.notExists(stage), "encode pre-created the staging directory")
            assertEquals(stage.toString(), encodeCaller.argv!![4])

            val decodeCaller = Caller()
            val decodeStatus = ShellParcelCommands.dispatch(
                listOf("decode", "--dir", stage.toString(), "--out", parent.resolve("out.bin").toString()),
                Sinks().io(), Theme.PLAIN, decodeCaller.call,
            )
            assertEquals(0, decodeStatus)
            assertTrue(Files.notExists(stage), "decode pre-created the staging directory")
        } finally {
            parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun seamFailureAndNonZeroResultsEmitOnlyFixedStatusLines() {
        val thrown = Sinks()
        val thrower = Caller(throws = true)
        assertEquals(1, ShellParcelCommands.dispatch(
            listOf("encode", "photo", "--dir", "d", "--to", FP, "--cert", "c"),
            thrown.io(), Theme.PLAIN, thrower.call,
        ))
        assertEquals(1, thrower.calls)
        assertEquals("parcel command failed", thrown.joined())
        assertClean(thrown.joined(), FP, SECRET, VERSION)

        val rejected = Sinks()
        val verifier = Caller(result = 3)
        assertEquals(3, ShellParcelCommands.dispatch(
            listOf("decode", "--dir", "d", "--out", "o"),
            rejected.io(), Theme.PLAIN, verifier.call,
        ))
        assertEquals(1, verifier.calls)
        assertEquals("parcel command failed", rejected.joined())
        assertFalse(rejected.joined().contains("copy-only"))
        assertClean(rejected.joined(), FP, SECRET, VERSION)
    }

    @Test
    fun aSuccessfulDispatchOnlyCallsTheSeamOnceWithCanonicalArgv() {
        val caller = Caller()
        val sinks = Sinks()
        val status = ShellParcelCommands.dispatch(
            listOf("parcel", "decode", "--dir=d", "--out=o"),
            sinks.io(), Theme.PLAIN, caller.call,
        )
        assertEquals(0, status)
        assertEquals(1, caller.calls)
        val argv = assertNotNull(caller.argv)
        assertEquals(6, argv.size)
        assertEquals("parcel", argv[0])
        assertEquals("decode", argv[1])
        assertEquals("--dir", argv[2])
        assertEquals("d", argv[3])
        assertEquals("--out", argv[4])
        assertEquals("o", argv[5])
        assertFalse(argv.any { it.startsWith("--send") || it.startsWith("--open") || it.startsWith("--download") })
        assertClean(sinks.joined())
    }
}
