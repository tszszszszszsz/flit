package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure tests: every clock is injected, no sink touches a real terminal and no
 * sleep, network or environment read is performed. The sampling and painting
 * sides are exercised independently and then through the thin driver.
 */
class ProgressRendererTest {

    private fun hex(n: Int, fill: Char = 'a'): String = fill.toString().repeat(n)

    @Test
    fun `zero or negative elapsed never divides and reports a zero rate`() {
        assertEquals(100L, ProgressSampler.MIN_SAMPLE_MS)
        assertEquals(100L, ProgressRenderer.MIN_PAINT_MS)

        assertEquals(0L, ProgressSampler.averageRate(1_000L, 0L))
        assertEquals(0L, ProgressSampler.averageRate(1_000L, -25L))
        assertEquals(0L, ProgressSampler.averageRate(0L, 100L))
        assertTrue(ProgressSampler.averageRate(1_000L, 100L) > 0L)

        val sampler = ProgressSampler()
        val first = sampler.sample(1_000L, 512L, 1_024L)
        assertEquals(0L, first.elapsedMs)
        assertEquals(0L, first.rateBps)
        assertEquals(512L, first.bytes)
    }

    @Test
    fun `sampling ignores callback bursts inside the 100 ms cap`() {
        val sampler = ProgressSampler()
        sampler.sample(0L, 0L) // zero-elapsed guard seeds the baseline
        assertEquals(0L, sampler.sample(1L, 1L * 1024 * 1024).rateBps)
        for (t in 2L..99L step 10L) {
            assertEquals(0L, sampler.sample(t, 2L * 1024 * 1024).rateBps, "burst at t=$t was accepted")
        }
        // dt = 100 ms from the seed at t=1, db = 2 MiB -> ~20 MB/s.
        val honest = sampler.sample(101L, 3L * 1024 * 1024)
        assertTrue(honest.rateBps in 18_000_000L..22_000_000L, "honest rate was ${honest.rateBps} B/s")
    }

    @Test
    fun `a rewind or stalled byte count never turns the rate negative`() {
        val sampler = ProgressSampler()
        sampler.sample(0L, 0L)
        sampler.sample(100L, 4L * 1024 * 1024)
        val peak = sampler.sample(200L, 8L * 1024 * 1024).rateBps
        assertTrue(peak > 0L)
        for ((t, bytes) in listOf(300L to 1L * 1024 * 1024, 400L to 1L * 1024 * 1024)) {
            val shown = sampler.sample(t, bytes).rateBps
            assertTrue(shown >= 0L, "negative rate at t=$t: $shown")
            assertTrue(shown <= peak, "a rewind accelerated the readout: $peak -> $shown")
        }
    }

    @Test
    fun `percent is clamped to 100 and an unknown total prints a question mark`() {
        assertEquals(50, ProgressSnapshot(50L, 100L, 100L, 0L).percent)
        assertEquals(100, ProgressSnapshot(200L, 100L, 100L, 0L).percent)
        assertEquals(0, ProgressSnapshot(0L, 100L, 100L, 0L).percent)
        assertNull(ProgressSnapshot(50L, null, 100L, 0L).percent)
        assertNull(ProgressSnapshot(50L, 0L, 100L, 0L).percent)

        val plain = Theme.PLAIN
        assertTrue(ProgressPainter.statusLine(ProgressSnapshot(50L, null, 100L, 0L), "x", plain).contains("?"))
        assertTrue(ProgressPainter.statusLine(ProgressSnapshot(50L, 100L, 100L, 0L), "x", plain).contains("50%"))
    }

    @Test
    fun `plain theme emits exactly a begin and an end line with no secret pin version or ESC`() {
        val lines = mutableListOf<String>()
        val renderer = ProgressRenderer({ 0L })
        val token = "bearer-SECRET-VALUE"
        val pin = hex(64)
        val hostile = "scan \u001B[31m$token v0.3.2 pin=$pin"
        val secrets = listOf(token, pin)

        renderer.begin(hostile, Theme.PLAIN, secrets, lines::add)
        for (t in listOf(0L, 50L, 150L, 1_000L)) {
            assertFalse(
                renderer.update(1_024L, hostile, Theme.PLAIN, 4_096L, secrets, lines::add),
                "plain mode must not paint intermediate progress",
            )
        }
        renderer.end(hostile, Theme.PLAIN, secrets, lines::add)

        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("transfer started:"))
        assertTrue(lines[1].startsWith("transfer finished:"))
        val joined = lines.joinToString("\n")
        assertFalse(joined.contains("\u001B"), "plain output carried an ESC byte")
        assertFalse(joined.contains(token), "plain output carried the token")
        assertFalse(joined.contains(pin), "plain output carried a full pin")
        assertFalse(joined.contains("0.3.2"), "plain output carried a version claim")
        assertFalse(joined.contains("bearer"), "plain output carried secret text")
    }

    @Test
    fun `interactive theme redraws with carriage return and caps paints at 100 ms`() {
        var clock = 0L
        val lines = mutableListOf<String>()
        val renderer = ProgressRenderer({ clock })
        val theme = Theme(colors = false, interactive = true)
        val label = "photo.bin"

        renderer.begin(label, theme, emptyList(), lines::add)
        assertEquals(1, lines.size)

        clock = 0L
        assertTrue(renderer.update(1_024L, label, theme, 4_096L, emptyList(), lines::add))
        assertEquals(2, lines.size)
        assertTrue(lines[1].startsWith(ProgressPainter.REDRAW))
        assertTrue(lines[1].contains("1024/4096"))

        clock = 50L
        assertFalse(renderer.update(2_048L, label, theme, 4_096L, emptyList(), lines::add))
        assertEquals(2, lines.size, "a redraw inside 100 ms must be suppressed")

        clock = ProgressRenderer.MIN_PAINT_MS
        assertTrue(renderer.update(4_096L, label, theme, 4_096L, emptyList(), lines::add))
        assertEquals(3, lines.size)
        assertTrue(lines[2].startsWith(ProgressPainter.REDRAW))

        renderer.end(label, theme, emptyList(), lines::add)
        assertEquals(4, lines.size)
        assertTrue(lines[3].startsWith(ProgressPainter.REDRAW))
        assertTrue(lines.none { it.contains("\u001B") }, "a non-colour TTY must not emit ESC")
    }

    @Test
    fun `peer label is scrubbed before it is styled in colour mode`() {
        val theme = Theme(colors = true, interactive = true)
        val token = "INJECTED-TOKEN"
        val hostile = "\u001B[31m$token v2.7.1"

        val begin = ProgressPainter.beginLine(hostile, theme, listOf(token))
        val status = ProgressPainter.statusLine(
            ProgressSnapshot(10L, 20L, 100L, 5L), hostile, theme, listOf(token),
        )
        for (line in listOf(begin, status)) {
            assertFalse(line.contains(token), "secret survived scrubbing: $line")
            assertFalse(line.contains("\u001B[31m"), "injected ESC survived scrubbing: $line")
            assertFalse(line.contains("[31m"), "SGR remnant survived scrubbing: $line")
            assertFalse(line.contains("2.7.1"), "version claim survived masking: $line")
            assertTrue(line.contains("\u001B[36m"), "the theme's own LABEL span is expected: $line")
        }
    }

    @Test
    fun `painting is pure and end reseeds the sampler for the next file`() {
        val snapshot = ProgressSnapshot(50L, 100L, 100L, 500L)
        val once = ProgressPainter.statusLine(snapshot, "a.bin", Theme.PLAIN)
        assertEquals(once, ProgressPainter.statusLine(snapshot, "a.bin", Theme.PLAIN))

        var clock = 0L
        val lines = mutableListOf<String>()
        val renderer = ProgressRenderer({ clock })
        val theme = Theme(colors = false, interactive = true)
        renderer.begin("a.bin", theme, emptyList(), lines::add)
        renderer.update(1_024L, "a.bin", theme, 4_096L, emptyList(), lines::add)
        renderer.end("a.bin", theme, emptyList(), lines::add)

        clock = 10_000L
        renderer.begin("b.bin", theme, emptyList(), lines::add)
        renderer.update(1_024L, "b.bin", theme, 4_096L, emptyList(), lines::add)
        assertTrue(lines.last().contains("0 B/s"), "a new file must start with a fresh rate baseline")
    }
}
