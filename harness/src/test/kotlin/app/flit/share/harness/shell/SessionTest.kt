package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure session tests: no environment, no terminal, no network, no real secret. */
class SessionTest {

    private val fakeFp = "ab".repeat(32)
    private val fakeSha = "cd".repeat(32)
    private val ticket = "flit://get?h=192.0.2.10&p=8877&f=${fakeFp.take(12)}&t=TEST_TOKEN_123"
    private val goodRow = ListRow("file-1", "photo.jpg", 4096L, fakeSha)

    @Test
    fun `default session is empty inert and redacted`() {
        val session = Session()
        assertEquals(SessionState(), session.state)
        assertEquals(SessionState(), session.redacted())
        assertEquals(emptyList(), session.applyDefaults(emptyList()))
        assertTrue(session.secrets().isEmpty())
        assertTrue(session.state.shortFpOnly)
    }

    @Test
    fun `observe merges non null fields and returns a fresh state`() {
        val session = Session(
            SessionState(
                currentTarget = "192.0.2.10:8877",
                currentPeerFp = fakeFp,
                lastList = listOf(goodRow),
                dest = "/tmp/flit-out",
                port = 8877,
            ),
        )
        val before = session.state
        val merged = session.observe(SessionState(currentCircleId = "circle_1", port = 9000))
        assertNotSame(before, merged)
        assertEquals(merged, session.state)
        assertEquals("circle_1", merged.currentCircleId)
        assertEquals(9000, merged.port)
        assertEquals(before.currentTarget, merged.currentTarget)
        assertEquals(before.currentPeerFp, merged.currentPeerFp)
        assertEquals(before.lastList, merged.lastList)
        assertEquals(before.dest, merged.dest)

        // A patch with no rows does not silently clear a catalogue used by `get 1`.
        val next = session.observe(SessionState(currentTarget = "192.0.2.11"))
        assertEquals(listOf(goodRow), next.lastList)
        assertEquals("192.0.2.11", next.currentTarget)
    }

    @Test
    fun `observe accepts only safe targets and registers ticket bearer values`() {
        val session = Session()
        val hostile = listOf(
            ticket,
            "--token abc",
            "host name",
            "a=b",
            "a&b",
            "a\u0001b",
            "\u001B[31mbad",
            "x".repeat(5000),
        )
        for (value in hostile) {
            val observed = session.observe(SessionState(currentTarget = value))
            assertNull(observed.currentTarget, "hostile target was retained")
            assertFalse(session.redacted().toString().contains("TEST_TOKEN_123"))
            assertFalse(session.redacted().toString().contains("\u001B"))
        }
        assertTrue(session.secrets().isNotEmpty(), "ticket value must reach the redactor")

        val aliased = session.observe(SessionState(currentTarget = "alpha-device"))
        assertEquals("alpha-device", aliased.currentTarget)
        val lan = session.observe(SessionState(currentTarget = "10.0.0.7:1234"))
        assertEquals("10.0.0.7:1234", lan.currentTarget)
    }

    @Test
    fun `observe validates fingerprints circle ids ports and rows`() {
        val session = Session()
        for (bad in listOf(fakeFp.dropLast(1), fakeFp + "0", "z".repeat(64), fakeFp.replace("ab", "gg"), "aa:bb")) {
            assertNull(session.observe(SessionState(currentPeerFp = bad)).currentPeerFp)
        }
        assertEquals(fakeFp, session.observe(SessionState(currentPeerFp = fakeFp)).currentPeerFp)
        assertEquals(fakeFp.uppercase(), session.observe(SessionState(currentPeerFp = fakeFp.uppercase())).currentPeerFp)

        for (bad in listOf("-circle", "circle 1", "circle=1", "circle&1", "c".repeat(65))) {
            assertNull(session.observe(SessionState(currentCircleId = bad)).currentCircleId)
        }
        assertEquals("Circle_1", session.observe(SessionState(currentCircleId = "Circle_1")).currentCircleId)

        for (bad in listOf(0, -1, 65536)) {
            assertNull(session.observe(SessionState(port = bad)).port)
        }
        assertEquals(65535, session.observe(SessionState(port = 65535)).port)
        assertEquals(1, session.observe(SessionState(port = 1)).port)

        val badRows = listOf(
            ListRow("a b", "name", 1L, fakeSha),
            ListRow("bad", "name", 1L, "xyz"),
            ListRow("ok", "na\u0001me", 1L, fakeSha),
            ListRow("neg", "name", -1L, fakeSha),
            ListRow("long", "n".repeat(257), 1L, fakeSha),
            ListRow("o".repeat(129), "name", 1L, fakeSha),
        )
        assertTrue(session.observe(SessionState(lastList = badRows)).lastList.isEmpty())

        val mixed = session.observe(SessionState(lastList = listOf(goodRow, badRows[0])))
        assertEquals(listOf(goodRow), mixed.lastList)

        val many = List(400) { ListRow("r$it", "n$it", 1L, fakeSha) }
        assertEquals(256, session.observe(SessionState(lastList = many)).lastList.size)
    }

    @Test
    fun `applyDefaults prepends fixed flags before user tokens and skips typed flags`() {
        val session = Session(
            SessionState(
                currentTarget = "192.0.2.10:8877",
                currentPeerFp = fakeFp,
                lastList = listOf(goodRow),
                dest = "/tmp/flit-out",
                port = 8877,
                currentCircleId = "circle_1",
            ),
        )

        assertEquals(listOf("--host-fp", fakeFp, "--dest", "/tmp/flit-out", "get", "1"), session.applyDefaults(listOf("get", "1")))
        assertEquals(listOf("--host-fp", fakeFp, "list"), session.applyDefaults(listOf("list")))
        assertEquals(listOf("--port", "8877", "host"), session.applyDefaults(listOf("host")))
        assertEquals(listOf("--circle", "circle_1", "circle", "post"), session.applyDefaults(listOf("circle", "post")))
        assertEquals(listOf("status"), session.applyDefaults(listOf("status")))
        assertEquals(emptyList(), session.applyDefaults(emptyList()))

        val typed = session.applyDefaults(listOf("get", "--host-fp", "other", "--dest", "/elsewhere", "1"))
        assertEquals(listOf("get", "--host-fp", "other", "--dest", "/elsewhere", "1"), typed)

        // Every injected element is a flag/value pair, never a remembered positional token.
        for (default in session.applyDefaults(listOf("get", "1")).take(4)) {
            assertTrue(default.startsWith("--") || default == fakeFp || default == "/tmp/flit-out")
        }
        assertFalse(session.applyDefaults(listOf("get")).contains("192.0.2.10:8877"))
    }

    @Test
    fun `applyDefaults folds aliases never injects secrets or consent flags`() {
        val session = Session(SessionState(currentPeerFp = fakeFp, dest = "/tmp/out", port = 7777))
        session.observe(SessionState(currentTarget = ticket))

        for (command in listOf("get", "download", "dl", "fetch", "list", "ls", "dir", "host", "share", "circle", "status")) {
            val effective = session.applyDefaults(listOf(command, "arg"))
            assertFalse(effective.contains("TEST_TOKEN_123"), "secret leaked into $command defaults")
            assertFalse(effective.any { it.startsWith("flit://") }, "ticket URI leaked into $command defaults")
            for (banned in listOf("--yes", "--relay", "--only-trusted", "--qr-only", "--all", "--hidden", "--token", "--pin")) {
                assertFalse(effective.contains(banned), "$command injected $banned")
            }
            val injected = effective.take(effective.size - 2)
            assertTrue(injected.size % 2 == 0, "$command injected an unpaired token")
            for (i in injected.indices step 2) assertTrue(injected[i].startsWith("--"))
        }

        // Over-long input is passed through untouched; the default count stays fixed.
        val longArgv = listOf("get") + List(5000) { "x" }
        val effective = session.applyDefaults(longArgv)
        assertEquals(longArgv.size + 4, effective.size)
        assertEquals(longArgv, effective.drop(4))
        assertTrue(session.secrets().isNotEmpty())
        session.clearSecrets()
        assertTrue(session.secrets().isEmpty())
    }

    @Test
    fun `redacted shortens the pin and drops hostile fields`() {
        val session = Session(
            SessionState(
                currentTarget = ticket,
                currentPeerFp = fakeFp,
                currentCircleId = "circle_1",
                lastList = listOf(goodRow),
                dest = "/tmp/flit-out",
                port = 8877,
            ),
        )
        val safe = session.redacted()
        assertEquals(fakeFp.take(12), safe.currentPeerFp)
        assertNull(safe.currentTarget)
        assertEquals(listOf(goodRow), safe.lastList)
        assertEquals(8877, safe.port)
        assertEquals("/tmp/flit-out", safe.dest)
        assertNotSame(session.state.lastList, safe.lastList)

        val text = safe.toString()
        assertFalse(text.contains(fakeFp))
        assertFalse(text.contains("TEST_TOKEN_123"))
        assertFalse(text.contains("flit://"))
        assertFalse(text.contains("\u001B"))
        assertFalse(text.any { it.isISOControl() })
        assertEquals(safe, session.redacted())

        val full = Session(session.state.copy(shortFpOnly = false))
        assertEquals(fakeFp, full.redacted().currentPeerFp)
    }

    @Test
    fun `secrets returns a snapshot and clearing keeps UI context`() {
        val session = Session(SessionState(currentPeerFp = fakeFp, dest = "/tmp/out", port = 1))
        session.observe(SessionState(currentTarget = ticket))
        val snapshot = session.secrets()
        assertTrue(snapshot.size >= 2)
        val before = session.state

        session.observe(SessionState(currentTarget = ticket))
        assertEquals(snapshot.size, session.secrets().size)

        session.clearSecrets()
        assertTrue(session.secrets().isEmpty())
        assertTrue(snapshot.isNotEmpty(), "callers must not be able to mutate the live set")
        assertEquals(before, session.state)
        assertEquals(fakeFp.take(12), session.redacted().currentPeerFp)
    }

    @Test
    fun `valid list row and 64 hex fingerprint survive validation`() {
        val row = ListRow("file-1", "photo.jpg", 4096L, "cd".repeat(32))
        val pin = "AB".repeat(32)
        val session = Session(SessionState(currentPeerFp = pin, lastList = listOf(row)))

        assertEquals(listOf(row), session.state.lastList, "opaque id, safe name and 64-hex sha must be kept")
        assertEquals(pin, session.state.currentPeerFp, "64-hex pin must be kept verbatim in memory")

        val merged = session.observe(SessionState(currentCircleId = "circle_1"))
        assertEquals(listOf(row), merged.lastList, "a sparse patch must not lose the catalogue")
        assertEquals(pin, merged.currentPeerFp)
        assertEquals(pin.take(12), session.redacted().currentPeerFp)
        assertFalse(session.redacted().toString().contains(pin))
    }

    @Test
    fun `code uri in any field is dropped and its token registered even when oversized`() {
        val session = Session()
        val longTicket = ticket + "&pad=" + "x".repeat(5000)
        val observed = session.observe(
            SessionState(
                currentTarget = longTicket,
                currentPeerFp = ticket,
                currentCircleId = ticket,
                dest = ticket,
                lastList = listOf(
                    ListRow("id", "name", 1L, ticket),
                    ListRow(ticket, "name", 1L, fakeSha),
                    ListRow("id", ticket, 1L, fakeSha),
                ),
            ),
        )

        assertNull(observed.currentTarget)
        assertNull(observed.currentPeerFp)
        assertNull(observed.currentCircleId)
        assertNull(observed.dest)
        assertTrue(observed.lastList.isEmpty())
        assertTrue(session.secrets().contains("TEST_TOKEN_123"), "bearer token must reach the redactor")
        assertFalse(session.redacted().toString().contains("TEST_TOKEN_123"))
        assertFalse(session.applyDefaults(listOf("get", "1")).any { it.contains("TEST_TOKEN_123") })

        assertEquals(fakeFp, session.observe(SessionState(currentPeerFp = fakeFp)).currentPeerFp)
    }
}
