package app.flit.share.harness.shell

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE composition of the W4 social and optional shell seams in their real call
 * order. Every network/one-shot edge is an injected [CallFake]; no socket, clock,
 * terminal, file, Gradle task or one-shot `main` is touched.
 *
 * The seams are composed exactly as the integrator wires them: each `commands()`
 * list feeds one [CommandRegistry], and each `dispatch` receives the injected
 * sinks, [Theme.PLAIN], a fresh [Session] where the contract requires one, and a
 * recording call fake. Consent is observed only through [ReplIo.readLine] and the
 * typed `--yes` switch -- no guard or decision type outside the W4 contract is
 * named here.
 *
 * The assertions pin the W4 security boundaries of the whole chain:
 * - no secret, version/tag claim, full 64-hex pin or ESC byte reaches a sink;
 * - a privileged or state-changing verb never reaches its seam without consent;
 * - `circle rekey` and every unsupported verb are fixed refusals that drop the
 *   submitted token and move no bytes through the injected seam.
 *
 * Only the exact signatures published in the W4 contract are used.
 */
class ShellSocialIntegrationTest {

    private val theme = Theme.PLAIN

    /** Captures every emitted line and controls the one injected answer. */
    private class Sinks(var answer: String? = "y") {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        var reads = 0
        var secretReads = 0

        fun io(): ReplIo = ReplIo(
            readLine = { reads++; answer },
            readSecret = { _ -> secretReads++; answer?.toCharArray() },
            out = { out += it },
            err = { err += it },
        )

        fun all(): List<String> = out + err
        fun joined(): String = all().joinToString("\n")

        fun reset() {
            out.clear(); err.clear(); reads = 0; secretReads = 0
        }
    }

    /** Records the canonical argv handed to a seam; optionally throws a hostile body. */
    private class CallFake(var result: Int = 0) {
        val argv = mutableListOf<List<String>>()
        var throwWith: String? = null

        fun call(): (List<String>) -> Int = { args ->
            argv += args
            throwWith?.let { throw IllegalStateException(it) }
            result
        }

        fun clear() {
            argv.clear()
        }
    }

    /** Records every durable pin write a QR seam attempts. */
    private class PinSink {
        val pins = mutableListOf<QrPin>()
        fun sink(): (QrPin) -> Unit = { pins += it }
    }

    private fun recorder(): Sinks = Sinks()

    // ==== registry / help composition ========================================

    @Test
    fun `every W4 surface registers in one closed registry with no rekey verb`() {
        val specs = ShellCommands.builtins() +
            ShellCircleCommands.commands() +
            ShellCourierCommands.commands() +
            ShellParcelCommands.commands() +
            ShellTrustCommands.commands() +
            ShellQrCommands.commands() +
            ShellRelayCommands.commands() +
            ShellPanicCommands.commands()
        val registry = CommandRegistry(specs)

        assertEquals(
            listOf("create", "join", "post", "poll", "vote", "file", "receipt", "pad", "role", "kick", "leave", "sync"),
            ShellCircleCommands.commands().map { it.name },
        )
        assertTrue(ShellCircleCommands.commands().all { it.group == "Circle" })
        assertEquals(
            listOf("drop", "carry", "receive", "status", "sweep"),
            ShellCourierCommands.commands().map { it.name },
        )
        assertEquals(listOf("encode", "decode"), ShellParcelCommands.commands().map { it.name })
        assertTrue(ShellParcelCommands.commands().all { it.group == "Carry" })
        assertEquals(
            listOf("gates", "trust", "pair"),
            ShellTrustCommands.commands().map { it.name },
        )
        assertTrue(ShellQrCommands.commands().all { it.group == "Operator" })

        // rekey is a recorded boundary: not registered, not completable.
        assertEquals(null, registry.resolve("rekey"))
        assertFalse(registry.completions("re").any { it.equals("rekey", ignoreCase = true) })

        val text = specs.joinToString("\n") {
            "${it.name} ${it.group} ${it.helpLine} ${it.detail} ${it.aliases}"
        }
        assertClean(text)
    }

    // ==== circle =============================================================

    @Test
    fun `circle exchange verb reaches the seam only with typed yes and clean output`() = runBlocking {
        val s = recorder()
        val f = CallFake()
        val status = ShellCircleCommands.dispatch(
            listOf("circle", "post", "--text", "hello", "--yes"),
            s.io(), theme, Session(), f.call(),
        )

        assertEquals(0, status)
        assertEquals(listOf(listOf("circle", "post", "--text", "hello")), f.argv)
        assertClean(s.joined())
    }

    @Test
    fun `circle privileged verbs refuse off TTY even with yes and never reach the seam`() = runBlocking {
        for (verb in listOf("role", "kick", "leave")) {
            val s = recorder()
            val f = CallFake()
            val tokens = listOf("circle", verb, "--target", SHORT_FP, "--yes")
            val status = ShellCircleCommands.dispatch(tokens, s.io(), theme, Session(), f.call())

            assertTrue(status != 0, "$verb must refuse without a TTY")
            assertTrue(f.argv.isEmpty(), "$verb must not reach the seam off a TTY")
            assertClean(s.joined())
        }

        // A piped affirmative answer is not a substitute for a TTY.
        val s = Sinks(answer = "yes")
        val f = CallFake()
        val status = ShellCircleCommands.dispatch(
            listOf("circle", "kick", "--target", SHORT_FP), s.io(), theme, Session(), f.call(),
        )
        assertTrue(status != 0)
        assertTrue(f.argv.isEmpty())
        assertClean(s.joined())
    }

    @Test
    fun `circle privileged verb reaches the seam once on a TTY answer`() = runBlocking {
        val tty = Theme(colors = false, interactive = true)
        val s = Sinks(answer = "y")
        val f = CallFake()
        val status = ShellCircleCommands.dispatch(
            listOf("circle", "role", "--target", SHORT_FP, "--role", "ADMIN"),
            s.io(), tty, Session(), f.call(),
        )

        assertEquals(0, status)
        assertEquals(
            listOf(listOf("circle", "role", "--target", SHORT_FP, "--role", "ADMIN")),
            f.argv,
        )
        assertFalse(s.joined().contains('\u001B'))
    }

    @Test
    fun `circle rekey and hostile input are fixed refusals with no seam call`() = runBlocking {
        // No rekey argv exists: the token is dropped, never forwarded or echoed.
        val s1 = recorder()
        val f1 = CallFake()
        assertEquals(
            2,
            ShellCircleCommands.dispatch(
                listOf("circle", "rekey", "--text", SECRET), s1.io(), theme, Session(), f1.call(),
            ),
        )
        assertTrue(f1.argv.isEmpty())
        assertFalse(s1.joined().contains(SECRET))
        assertClean(s1.joined())

        // A control byte in a value fails closed before the seam.
        val s2 = recorder()
        val f2 = CallFake()
        val status = ShellCircleCommands.dispatch(
            listOf("circle", "post", "--text", "$SECRET $VERSION $FULL_PIN \u001B[31m", "--yes"),
            s2.io(), theme, Session(), f2.call(),
        )
        assertTrue(status != 0)
        assertTrue(f2.argv.isEmpty())
        assertClean(s2.joined())

        // A clean-looking but hostile message is forwarded to the seam, never to a sink.
        val s3 = recorder()
        val f3 = CallFake()
        val hostile = "$SECRET $VERSION"
        assertEquals(
            0,
            ShellCircleCommands.dispatch(
                listOf("circle", "post", "--text", hostile, "--yes"),
                s3.io(), theme, Session(), f3.call(),
            ),
        )
        assertEquals(listOf(hostile), f3.argv.first().drop(3))
        assertClean(s3.joined())
    }

    // ==== courier ============================================================

    @Test
    fun `courier state verbs need consent while read and local verbs do not`() {
        // receive without consent: nothing is opened and the seam is untouched.
        val s1 = Sinks(answer = null)
        val f1 = CallFake()
        assertEquals(
            2,
            ShellCourierCommands.dispatch(listOf("courier", "receive"), s1.io(), theme, f1.call()),
        )
        assertTrue(f1.argv.isEmpty())
        assertClean(s1.joined())

        // receive with typed yes: one canonical argv, nothing else.
        val s2 = recorder()
        val f2 = CallFake()
        assertEquals(
            0,
            ShellCourierCommands.dispatch(listOf("courier", "receive", "--yes"), s2.io(), theme, f2.call()),
        )
        assertEquals(listOf(listOf("courier", "receive")), f2.argv)
        assertClean(s2.joined())

        // sweep changes local state: consent is required on every invocation.
        val s3 = Sinks(answer = null)
        val f3 = CallFake()
        assertEquals(
            2,
            ShellCourierCommands.dispatch(listOf("courier", "sweep"), s3.io(), theme, f3.call()),
        )
        assertTrue(f3.argv.isEmpty())
        assertClean(s3.joined())

        // status is a read; drop is the explicit local operator action.
        val s4 = recorder()
        val f4 = CallFake()
        assertEquals(0, ShellCourierCommands.dispatch(listOf("courier", "status"), s4.io(), theme, f4.call()))
        assertEquals(0, ShellCourierCommands.dispatch(
            listOf("courier", "drop", "--to", SHORT_FP, "--text", "note"), s4.io(), theme, f4.call(),
        ))
        assertEquals(
            listOf(
                listOf("courier", "status"),
                listOf("courier", "drop", "--to", SHORT_FP, "--text", "note"),
            ),
            f4.argv,
        )
        assertTrue(s4.joined().contains("operator step"))
        assertClean(s4.joined())
    }

    @Test
    fun `courier unsupported verbs and hostile fields are fixed refusals`() {
        for (tokens in listOf(
            listOf("courier", "postParcel", "--to", SECRET),
            listOf("courier", "ack", "--to", SECRET),
            listOf("courier", "receive", "--invite", HOSTILE_URI),
        )) {
            val s = recorder()
            val f = CallFake()
            assertTrue(
                ShellCourierCommands.dispatch(tokens, s.io(), theme, f.call()) != 0,
                "unsupported courier input must refuse: $tokens",
            )
            assertTrue(f.argv.isEmpty(), "no courier bytes may reach the seam")
            for (canary in listOf(SECRET, TOKEN, FULL_PIN)) {
                assertFalse(s.joined().contains(canary), "courier echoed a canary for $tokens")
            }
            assertClean(s.joined())
        }
    }

    // ==== parcel =============================================================

    @Test
    fun `parcel builds copy only argv and never forwards a send verb`() {
        val s = recorder()
        val f = CallFake()
        assertEquals(
            0,
            ShellParcelCommands.dispatch(
                listOf("parcel", "encode", "payload", "--dir", "frames", "--to", SHORT_FP, "--cert", "cert.pem"),
                s.io(), theme, f.call(),
            ),
        )
        assertEquals(
            listOf(listOf("parcel", "encode", "payload", "--dir", "frames", "--to", SHORT_FP, "--cert", "cert.pem")),
            f.argv,
        )
        val text = s.joined()
        assertTrue(text.contains("copy-only"))
        assertTrue(text.contains("no auto-send"))
        assertClean(text)

        val s2 = recorder()
        val f2 = CallFake()
        assertEquals(
            2,
            ShellParcelCommands.dispatch(listOf("parcel", "send", "--dir", "frames"), s2.io(), theme, f2.call()),
        )
        assertTrue(f2.argv.isEmpty())
        assertClean(s2.joined())
    }

    // ==== trust / gates ======================================================

    @Test
    fun `trust gates default off and an empty roster blocks enable`() {
        val session = Session()
        val s = recorder()
        val f = CallFake()

        assertEquals(0, ShellTrustCommands.dispatch(listOf("gates"), s.io(), theme, session, f.call()))
        assertTrue(s.joined().contains("onlyTrusted=off"))
        assertTrue(s.joined().contains("qrOnly=off"))

        s.reset()
        assertTrue(
            ShellTrustCommands.dispatch(listOf("gates", "on", "only-trusted"), s.io(), theme, session, f.call()) != 0,
        )
        assertTrue(f.argv.isEmpty())
        assertClean(s.joined())

        s.reset()
        assertEquals(0, ShellTrustCommands.dispatch(listOf("gates"), s.io(), theme, session, f.call()))
        assertTrue(s.joined().contains("onlyTrusted=off"))
        assertClean(s.joined())
    }

    @Test
    fun `pair needs consent and injects no gate flag or caller token into the seam`() {
        val s1 = Sinks(answer = null)
        val f1 = CallFake()
        val base = listOf("pair", "circle1", "--host", "10.0.0.2", "--invite", SECRET, "--host-fp", FULL_PIN)
        assertEquals(
            2,
            ShellTrustCommands.dispatch(base, s1.io(), theme, Session(), f1.call()),
        )
        assertTrue(f1.argv.isEmpty())
        assertFalse(s1.joined().contains(SECRET))
        assertFalse(s1.joined().contains(FULL_PIN))
        assertClean(s1.joined())

        val s2 = recorder()
        val f2 = CallFake()
        assertEquals(
            0,
            ShellTrustCommands.dispatch(base + "--yes", s2.io(), theme, Session(), f2.call()),
        )
        assertEquals(1, f2.argv.size)
        val argv = f2.argv.first()
        assertEquals("circle", argv[0])
        assertEquals("join", argv[1])
        assertFalse(argv.any { it.startsWith("--only-trusted") || it.startsWith("--qr-only") })
        assertFalse(argv.contains(TOKEN))
        assertClean(s2.joined())

        // A gate flag in the shell request is a refusal, never a forwarded argv.
        val s3 = recorder()
        val f3 = CallFake()
        assertTrue(
            ShellTrustCommands.dispatch(
                base + listOf("--yes", "--only-trusted"), s3.io(), theme, Session(), f3.call(),
            ) != 0,
        )
        assertTrue(f3.argv.isEmpty())
        assertClean(s3.joined())
    }

    // ==== qr / relay / panic (optional surfaces) =============================

    @Test
    fun `qr authority and confirmation boundaries never write a pin without consent`() {
        for (tokens in listOf(
            listOf("qr", "pair", HOSTILE_URI),
            listOf("qr", "scan", HOSTILE_URI),
            listOf("qr", "add", HOSTILE_URI),
        )) {
            val s = recorder()
            val pins = PinSink()
            assertTrue(
                ShellQrCommands.dispatch(tokens, s.io(), theme, Session(), pins.sink()) != 0,
                "unsupported pairing authority must refuse: $tokens",
            )
            assertTrue(pins.pins.isEmpty(), "qr must not write a pin for an untrusted code")
            for (canary in listOf(SECRET, TOKEN, FULL_PIN)) {
                assertFalse(s.joined().contains(canary), "qr echoed a canary")
            }
            assertClean(s.joined())
        }
    }

    @Test
    fun `relay and panic refuse unsupported verbs and keep output clean`() {
        val s1 = recorder()
        val f1 = CallFake()
        assertTrue(
            ShellRelayCommands.dispatch(listOf("relay", "dial", "--token", SECRET), s1.io(), theme, f1.call()) != 0,
        )
        assertTrue(f1.argv.isEmpty())
        assertClean(s1.joined())

        val s2 = recorder()
        val f2 = CallFake()
        assertTrue(
            ShellPanicCommands.dispatch(
                listOf("panic", "forward", "--text", "$SECRET $VERSION"), s2.io(), theme, f2.call(),
            ) != 0,
        )
        assertTrue(f2.argv.isEmpty())
        assertClean(s2.joined())

        // No consent flag: a panic send must not forward bytes through the seam.
        val s3 = Sinks(answer = null)
        val f3 = CallFake()
        val status = ShellPanicCommands.dispatch(
            listOf("panic", "send", "--text", SECRET), s3.io(), theme, f3.call(),
        )
        assertTrue(status == 0 || status == 2, "unexpected panic status $status")
        assertTrue(f3.argv.isEmpty(), "panic send must not forward without consent")
        assertClean(s3.joined())
    }

    // ==== failure and full-composition paths =================================

    @Test
    fun `a hostile seam failure body never reaches a sink`() = runBlocking {
        val hostile = "$SECRET $VERSION $FULL_PIN \u001B[31m"

        val s1 = recorder()
        val f1 = CallFake().apply { throwWith = hostile }
        assertTrue(
            ShellCircleCommands.dispatch(
                listOf("circle", "post", "--text", "note", "--yes"), s1.io(), theme, Session(), f1.call(),
            ) == 1,
        )
        assertClean(s1.joined())

        val s2 = recorder()
        val f2 = CallFake().apply { throwWith = hostile }
        assertEquals(1, ShellCourierCommands.dispatch(listOf("courier", "status"), s2.io(), theme, f2.call()))
        assertClean(s2.joined())

        val s3 = recorder()
        val f3 = CallFake().apply { throwWith = hostile }
        assertEquals(
            1,
            ShellParcelCommands.dispatch(
                listOf("parcel", "decode", "--dir", "frames", "--out", "out.bin"), s3.io(), theme, f3.call(),
            ),
        )
        assertClean(s3.joined())

        val s4 = recorder()
        val f4 = CallFake().apply { throwWith = hostile }
        assertEquals(
            1,
            ShellTrustCommands.dispatch(
                listOf("pair", "circle1", "--host", "10.0.0.2", "--invite", SECRET, "--host-fp", FULL_PIN, "--yes"),
                s4.io(), theme, Session(), f4.call(),
            ),
        )
        assertClean(s4.joined())
    }

    @Test
    fun `full composed W4 session under plain carries no secret version pin or escape`() = runBlocking {
        val collected = ArrayList<String>()
        var reached = 0

        suspend fun run(block: suspend (Sinks, CallFake) -> Int, tokens: List<String>, answer: String? = "y") {
            val s = Sinks(answer)
            val f = CallFake()
            val status = block(s, f)
            assertTrue(status in 0..2, "unexpected status $status for $tokens")
            if (f.argv.isNotEmpty()) reached++
            collected.addAll(s.all())
        }

        run({ s, f -> ShellCircleCommands.dispatch(
            listOf("circle", "sync", "--yes"), s.io(), theme, Session(), f.call(),
        ) }, listOf("circle", "sync"))
        run({ s, f -> ShellCircleCommands.dispatch(
            listOf("circle", "rekey", "--text", SECRET), s.io(), theme, Session(), f.call(),
        ) }, listOf("circle", "rekey"))
        run({ s, f -> ShellCourierCommands.dispatch(
            listOf("courier", "receive", "--yes"), s.io(), theme, f.call(),
        ) }, listOf("courier", "receive"))
        run({ s, f -> ShellCourierCommands.dispatch(
            listOf("courier", "postParcel", "--to", SECRET), s.io(), theme, f.call(),
        ) }, listOf("courier", "postParcel"))
        run({ s, f -> ShellParcelCommands.dispatch(
            listOf("parcel", "encode", "payload", "--dir", "frames", "--to", SHORT_FP, "--cert", "cert.pem"),
            s.io(), theme, f.call(),
        ) }, listOf("parcel", "encode"))
        run({ s, f -> ShellTrustCommands.dispatch(
            listOf("pair", "circle1", "--host", "10.0.0.2", "--invite", SECRET, "--host-fp", FULL_PIN, "--yes"),
            s.io(), theme, Session(), f.call(),
        ) }, listOf("pair"))
        run({ s, _ -> ShellQrCommands.dispatch(
            listOf("qr", "add", HOSTILE_URI), s.io(), theme, Session(), PinSink().sink(),
        ) }, listOf("qr", "add"))
        run({ s, f -> ShellRelayCommands.dispatch(
            listOf("relay", "dial", "--token", SECRET), s.io(), theme, f.call(),
        ) }, listOf("relay", "dial"))
        run({ s, f -> ShellPanicCommands.dispatch(
            listOf("panic", "forward", "--text", SECRET), s.io(), theme, f.call(),
        ) }, listOf("panic", "forward"))

        assertTrue(reached > 0, "the composed session must reach at least one seam")
        val text = collected.joinToString("\n")
        assertTrue(text.isNotBlank())
        assertClean(text)
    }

    /** No ESC, secret, bearer token, version/tag claim or full 64-hex pin may escape. */
    private fun assertClean(text: String) {
        assertFalse(text.contains('\u001B'), "ESC byte reached a sink: $text")
        assertFalse(text.contains(SECRET), "secret reached a sink")
        assertFalse(text.contains(TOKEN), "bearer token reached a sink")
        assertFalse(text.contains(VERSION), "version claim reached a sink")
        assertFalse(text.contains(FULL_PIN), "full pin reached a sink")
        assertFalse(Regex("[0-9A-Fa-f]{64,}").containsMatchIn(text), "64-hex pin reached a sink")
        assertFalse(Regex("""v\d+\.\d+""").containsMatchIn(text), "version tag reached a sink")
        for (claim in listOf("0.3.1", "0.3.2", "v0.3", "powered by")) {
            assertFalse(text.contains(claim, ignoreCase = true), "version/tag claim leaked: $claim")
        }
    }

    /** Recognisable canaries. They are deliberately never asserted in clear text. */
    private companion object {
        const val SECRET = "SOCIAL-CANARY-SECRET-7k2m"
        const val VERSION = "v9.9.9-SOCIAL-VERSION-CANARY"
        const val TOKEN = "BearerTokSocial9Q7m2Lp4Z"
        const val SHORT_FP = "B1D2C3A4E5F6"
        val FULL_PIN: String = "B".repeat(64)
        val HOSTILE_URI = "flit://pair?t=$TOKEN&s=$FULL_PIN"
    }
}
