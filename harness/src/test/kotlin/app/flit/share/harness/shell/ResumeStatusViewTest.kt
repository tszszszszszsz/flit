package app.flit.share.harness.shell

import app.flit.share.protocol.client.TransferException
import app.flit.share.protocol.client.TransferUnreachable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE tests for the resume/status view: no socket, clock, environment or terminal.
 * Every pin and token below is synthetic. The tests pin the exact PLAIN layout,
 * the honest-boundary lines, the owed-vs-transient status mapping, the bounded
 * tail, and a whole-surface scan for secret, version, full-pin and ESC leakage.
 */
class ResumeStatusViewTest {

    private val fullPin = "0123456789abcdef".repeat(4)
    private val boundaryLines = listOf(
        "No remote part list is exposed by this shell.",
        "get is non-resumable: an interrupted download is removed and restarted from the start.",
    )

    private fun lines(block: ((String) -> Unit) -> Unit): List<String> {
        val collected = ArrayList<String>()
        block { collected.add(it) }
        return collected
    }

    @Test
    fun `unreachable is owed and prepare failure is transient`() {
        assertEquals(TransferStatus.OWED, ResumeStatusView.statusOf(TransferUnreachable("carrier died")))
        assertEquals(TransferStatus.TRANSIENT, ResumeStatusView.statusOf(TransferException(409, "busy")))
        assertEquals(TransferStatus.TRANSIENT, ResumeStatusView.statusOf(TransferException(503, "down")))
    }

    @Test
    fun `anything else is unknown and never reads the exception detail`() {
        val hostile = RuntimeException("flit://get?t=LEAKME v9.9.9 $fullPin \u001B[31m")
        assertEquals(TransferStatus.UNKNOWN, ResumeStatusView.statusOf(hostile))
    }

    @Test
    fun `render prints a numbered bounded view then the honest boundary lines`() {
        val rendered = lines {
            ResumeStatusView.render(
                listOf(
                    TransferObservation("report.bin", TransferStatus.ACCEPTED),
                    TransferObservation("photo.jpg", TransferStatus.OWED),
                    TransferObservation("notes.txt", TransferStatus.TRANSIENT),
                ),
                Theme.PLAIN,
                emptyList(),
                it,
            )
        }
        assertEquals(
            listOf(
                "Transfer status",
                "  1. report.bin: accepted (transfer concluded)",
                "  2. photo.jpg: owed (no receiver answer; retry later, not a failure)",
                "  3. notes.txt: transient (receiver busy; safe to retry)",
            ) + boundaryLines,
            rendered,
        )
    }

    @Test
    fun `empty render still states the boundary`() {
        val rendered = lines { ResumeStatusView.render(emptyList(), Theme.PLAIN, emptyList(), it) }
        assertEquals(listOf("Transfer status") + boundaryLines, rendered)
    }

    @Test
    fun `boundary is available on its own without any observed outcome`() {
        assertEquals(boundaryLines, lines { ResumeStatusView.boundary(Theme.PLAIN, it) })
    }

    @Test
    fun `render scrubs secrets version full pins and escape bytes under plain`() {
        val secret = "tok_SECRET_12345"
        val hostileLabel = "flit://get?t=$secret&n=report \u001B[31m v9.9.9 $fullPin"
        val rendered = lines {
            ResumeStatusView.render(
                listOf(TransferObservation(hostileLabel, TransferStatus.OWED)),
                Theme.PLAIN,
                listOf(secret),
                it,
            )
        }
        val text = rendered.joinToString("\n")
        assertFalse(text.contains(secret), "secret leaked")
        assertFalse(text.contains(fullPin), "full pin leaked")
        assertFalse(text.contains("9.9.9"), "version leaked")
        assertFalse(text.contains("\u001B"), "ESC leaked")
        assertFalse(text.contains("flit://"), "ticket URI leaked")
        assertFalse(text.contains("accepted"), "status was not mapped")
        assertTrue(
            rendered[1].startsWith("  1. ?:") || rendered[1].startsWith("  1. <redacted>:"),
            "hostile ticket label was not fail-closed: ${rendered[1]}",
        )
        assertTrue(text.contains("owed (no receiver answer; retry later, not a failure)"))
    }

    @Test
    fun `no remote inventory is claimed even with outcomes present`() {
        val text = lines {
            ResumeStatusView.render(
                listOf(TransferObservation("a.bin", TransferStatus.DECLINED)),
                Theme.PLAIN,
                emptyList(),
                it,
            )
        }.joinToString("\n")
        assertTrue(text.contains("No remote part list is exposed by this shell."))
        assertFalse(text.contains("parts available"), "must not claim a remote part inventory")
        assertTrue(text.contains("declined (peer refused)"))
    }

    @Test
    fun `render caps observations with a fixed tail that echoes no label`() {
        val observations = (0..32).map { TransferObservation("item-$it".padStart(7, '0'), TransferStatus.UNKNOWN) }
        val rendered = lines { ResumeStatusView.render(observations, Theme.PLAIN, emptyList(), it) }
        assertEquals(32, rendered.count { Regex("""^  \d+\.""").containsMatchIn(it) })
        assertTrue(rendered.contains("  ... 1 more (not shown)."))
        assertFalse(rendered.any { it.contains("0000032") }, "truncated tail label was echoed")
    }

    @Test
    fun `styled rendering still masks secrets before any sink`() {
        val secret = "tok_COLOR_SECRET"
        val rendered = lines {
            ResumeStatusView.render(
                listOf(TransferObservation("file $secret", TransferStatus.TRANSIENT)),
                Theme(colors = true, interactive = true),
                listOf(secret),
                it,
            )
        }
        val text = rendered.joinToString("\n")
        assertTrue(text.contains("\u001B["), "colour mode should emit SGR")
        assertFalse(text.contains(secret), "secret leaked in colour mode")
        assertTrue(text.contains(ShellRedact.MASK))
    }
}
