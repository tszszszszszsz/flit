package app.flit.share.harness.shell

import app.flit.share.harness.ParsedArgs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure lifecycle tests: the injected [ShellHostSession.HostLauncher] records argv
 * or blocks on latches. No socket is opened, no `main` is called and no process is
 * exited, so the real [app.flit.share.harness.DownloadCli.host] is never entered.
 */
class ShellHostSessionTest {

    private val token = "B".repeat(22)

    private fun waitFor(timeoutMs: Long = 2_000, check: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (check()) return true
            Thread.sleep(5)
        }
        return check()
    }

    @Test
    fun `public two-arg constructor starts idle and is safe to close`() {
        val session = ShellHostSession({}, {})
        assertEquals("host idle", session.status())
        session.stop()
        session.close()
        assertEquals("host idle", session.status())
    }

    @Test
    fun `start builds a host argv that parses the flags and never echoes the token`() {
        val seen = AtomicReference<List<String>>()
        val done = CountDownLatch(1)
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val session = ShellHostSession({ line -> out.add(line) }, { line -> err.add(line) }, ShellHostSession.HostLauncher { argv ->
            seen.set(argv)
            done.countDown()
            0
        })

        assertEquals(0, session.start(listOf("host", "--dir", "share", "--port", "7777", "--token", token, "--http")))
        assertTrue(done.await(2, TimeUnit.SECONDS))

        val argv = seen.get()
        assertEquals("host", argv.first())
        val parsed = ParsedArgs(argv.toTypedArray())
        assertEquals("share", parsed.opt("--dir"))
        assertEquals("7777", parsed.opt("--port"))
        assertEquals(token, parsed.opt("--token"))
        assertTrue(parsed.has("--http"))
        assertTrue(out.none { it.contains(token) })
        assertTrue(err.none { it.contains(token) })
        session.stop()
    }

    @Test
    fun `command alias and missing command token fold to canonical host argv`() {
        for (input in listOf(listOf("share", "--dir", "d"), listOf("--dir", "d"))) {
            val captured = AtomicReference<List<String>>()
            val done = CountDownLatch(1)
            val session = ShellHostSession({}, {}, ShellHostSession.HostLauncher { argv ->
                captured.set(argv)
                done.countDown()
                0
            })

            assertEquals(0, session.start(input))
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals("host", captured.get().first())
            assertEquals("d", ParsedArgs(captured.get().toTypedArray()).opt("--dir"))
            session.stop()
        }
    }

    private val abandoned = "host abandoned (child server/discovery may remain bound until JVM exit)"

    @Test
    fun `status tracks idle running and abandoned phases`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = ShellHostSession({}, {}, ShellHostSession.HostLauncher {
            entered.countDown()
            release.await()
            0
        })

        assertEquals("host idle", session.status())
        assertEquals(0, session.start(listOf("host", "--dir", "share")))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertEquals("host running", session.status())

        session.stop()
        assertEquals(abandoned, session.status())
        session.stop()
        assertEquals(abandoned, session.status())
        release.countDown()
    }

    @Test
    fun `close abandons the helper`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = ShellHostSession({}, {}, ShellHostSession.HostLauncher {
            entered.countDown()
            release.await()
            0
        })
        assertEquals(0, session.start(listOf("host")))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        session.close()
        assertEquals(abandoned, session.status())
        release.countDown()
    }

    @Test
    fun `stopped status states the open teardown boundary without claiming graceful shutdown`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val err = mutableListOf<String>()
        val session = ShellHostSession({}, { line -> err.add(line) }, ShellHostSession.HostLauncher {
            entered.countDown()
            release.await()
            0
        })

        assertEquals(0, session.start(listOf("host", "--token", token)))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        session.stop()
        val status = session.status()
        assertTrue(status.contains("abandoned"))
        assertTrue(status.contains("may remain bound until JVM exit"))
        assertFalse(status.contains("graceful"))
        assertFalse(status.equals("host stopped"))
        assertTrue(status.none { it == '\u001B' })
        assertFalse(status.contains(token))
        assertTrue(err.none { it.contains(token) })
        release.countDown()
    }

    @Test
    fun `a later start is allowed by the class but the abandoned child may still hold its ports`() {
        val launches = AtomicInteger(0)
        val session = ShellHostSession({}, {}, ShellHostSession.HostLauncher {
            launches.incrementAndGet()
            0
        })

        assertEquals(0, session.start(listOf("host", "--port", "7777")))
        assertTrue(waitFor { session.status() == abandoned || launches.get() == 1 })
        session.stop()
        assertEquals(abandoned, session.status())

        // The injected launcher has no real sockets, so this only proves the class
        // permits a restart; a real DownloadCli.host may fail to rebind ports 7777.
        assertEquals(0, session.start(listOf("host", "--port", "7777")))
        assertTrue(waitFor { launches.get() == 2 })
        assertEquals(2, launches.get())
        session.close()
    }

    @Test
    fun `a second start while running is refused and never re-launches`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val launches = AtomicInteger(0)
        val err = mutableListOf<String>()
        val session = ShellHostSession({}, { line -> err.add(line) }, ShellHostSession.HostLauncher {
            launches.incrementAndGet()
            entered.countDown()
            release.await()
            0
        })

        assertEquals(0, session.start(listOf("host", "--dir", "share", "--token", token)))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val before = launches.get()
        assertEquals(2, session.start(listOf("host", "--token", token)))
        assertEquals(before, launches.get())
        assertTrue(err.any { it.contains("already running") })
        assertTrue(err.none { it.contains(token) })
        session.stop()
        release.countDown()
    }

    @Test
    fun `unsafe arguments are refused before any helper is launched`() {
        val launches = AtomicInteger(0)
        val err = mutableListOf<String>()
        val session = ShellHostSession({}, { line -> err.add(line) }, ShellHostSession.HostLauncher {
            launches.incrementAndGet()
            0
        })
        val ticket = "flit://get?h=10.0.0.2&p=8877&s=1&f=${"a".repeat(64)}&t=leaked-token"
        val bad = listOf(
            emptyList<String>(),
            listOf("host", "--token", "a\u001B[31mb"),
            listOf("host", "--token", ticket),
            List(65) { "--x" },
        )

        bad.forEach { assertEquals(2, session.start(it)) }
        assertEquals(0, launches.get())
        assertEquals("host idle", session.status())
        assertTrue(err.all { it.contains("refused unsafe") })
        assertTrue(err.none { it.contains("leaked-token") })
        assertTrue(err.none { it.contains("\u001B") })
    }

    @Test
    fun `a failing helper is reflected in status without a value in either sink`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val session = ShellHostSession({ line -> out.add(line) }, { line -> err.add(line) }, ShellHostSession.HostLauncher {
            entered.countDown()
            release.await()
            2
        })

        assertEquals(0, session.start(listOf("host", "--token", token)))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        release.countDown()
        assertTrue(waitFor { session.status() == "host failed (exit 2)" })
        assertTrue(out.none { it.contains(token) })
        assertTrue(err.none { it.contains(token) })
        assertFalse(session.status().contains("\u001B"))
        session.stop()
    }

    @Test
    fun `no emitted string contains a full pin a token a version tag or an escape byte`() {
        val pin = "c".repeat(64)
        val err = mutableListOf<String>()
        val session = ShellHostSession({}, { line -> err.add(line) }, ShellHostSession.HostLauncher { 3 })

        assertEquals(0, session.start(listOf("host", "--token", token, "--dir", pin)))
        assertTrue(waitFor { session.status().startsWith("host failed") })
        val emitted = err + session.status()
        assertTrue(emitted.none { it.contains(pin) })
        assertTrue(emitted.none { it.contains(token) })
        assertTrue(emitted.none { it.contains("\u001B") })
        assertFalse(Regex("[0-9a-fA-F]{64,}").containsMatchIn(emitted.joinToString(" ")))
        session.stop()
    }
}
