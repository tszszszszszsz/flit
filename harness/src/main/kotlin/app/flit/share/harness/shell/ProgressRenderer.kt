package app.flit.share.harness.shell

import app.flit.share.FlitSpeed

/**
 * Immutable observation of one transfer instant. No clock, socket or sink is
 * carried: a [ProgressSnapshot] is the only thing that crosses from sampling to
 * painting. [totalBytes] is null when the remote catalogue did not declare a
 * size, in which case [percent] is null and the painter prints `?`.
 */
data class ProgressSnapshot(
    val bytes: Long,
    val totalBytes: Long?,
    val elapsedMs: Long,
    val rateBps: Long,
) {
    /** 0..100, or null when the total is unknown or not positive. */
    val percent: Int?
        get() = if (totalBytes != null && totalBytes > 0L) {
            ((bytes.coerceAtLeast(0L).toDouble() / totalBytes.toDouble()) * 100.0)
                .toInt().coerceIn(0, 100)
        } else {
            null
        }
}

/**
 * Pure sampling side of the split. The clock is injected, no I/O happens here,
 * and nothing is styled. Rate smoothing reuses [FlitSpeed], the app's existing
 * estimator: a burst of progress callbacks inside [MIN_SAMPLE_MS] cannot inflate
 * the readout, and a re-report or rewind cannot make it negative.
 *
 * The `bytes / elapsed` division is guarded explicitly: a zero or negative
 * elapsed window seeds the baseline and reports rate 0, never Infinity/NaN and
 * never an exception.
 */
class ProgressSampler(
    private val minSampleMs: Long = MIN_SAMPLE_MS,
    private val speed: FlitSpeed = FlitSpeed(minSampleMs = minSampleMs),
) {
    private var startMs = -1L

    /** Feed one observation and return a pure snapshot. */
    fun sample(nowMs: Long, bytes: Long, totalBytes: Long? = null): ProgressSnapshot {
        if (startMs < 0L) startMs = nowMs
        val elapsed = nowMs - startMs
        val safeBytes = bytes.coerceAtLeast(0L)
        if (elapsed <= 0L) {
            // Zero-elapsed guard: seed the baseline, never divide by zero.
            return ProgressSnapshot(safeBytes, totalBytes, 0L, 0L)
        }
        val rate = speed.sample(nowMs, safeBytes).coerceAtLeast(0L)
        return ProgressSnapshot(safeBytes, totalBytes, elapsed, rate)
    }

    /** Forget the previous file's baseline and clock. */
    fun reset() {
        startMs = -1L
        speed.reset()
    }

    companion object {
        /** ~10 Hz: the existing transfer paint/sample cap. */
        const val MIN_SAMPLE_MS: Long = 100L

        /**
         * Pure one-shot `bytes / elapsed` in B/s with the same zero guard.
         * Exposed for callers that need a rate without a stateful estimator.
         */
        fun averageRate(bytes: Long, elapsedMs: Long): Long {
            if (bytes <= 0L || elapsedMs <= 0L) return 0L
            val value = bytes.toDouble() * 1000.0 / elapsedMs.toDouble()
            return if (value.isNaN() || value.isInfinite() || value <= 0.0) {
                0L
            } else {
                value.toLong().coerceAtMost(Long.MAX_VALUE)
            }
        }
    }
}

/**
 * Pure painting side of the split: snapshot + peer label in, one line out. No
 * clock, no sink and no theme decision is made here.
 *
 * Peer-supplied labels are scrubbed by [ShellRedact] and masked for version
 * claims *before* [Theme.render] is allowed to style them. Fixed strings carry
 * no token, version, tag or ESC sequence; in colour mode the only ESC bytes are
 * the theme's own SGR spans, applied after scrubbing.
 */
object ProgressPainter {

    /** Carriage-return overwrite: redraw without an ESC cursor sequence. */
    const val REDRAW: String = "\r"

    /** An ESC-stripped SGR sequence leaves "[31m" as printable text. */
    private val SGR_REMNANT = Regex("""\[[0-9;?]*[A-Za-z]""")

    private val VERSION_CLAIM = Regex(
        """\b(?:version|ver|v)[-_\s]*\d+(?:\.\d+){1,3}\b|(?<![\d.])\d+\.\d+\.\d+(?![\d.])""",
        RegexOption.IGNORE_CASE,
    )

    /** Scrub first, fail closed on control remnants, mask versions, style last. */
    private fun safeLabel(label: String, theme: Theme, secrets: Collection<String>): String {
        val scrubbed = ShellRedact.scrub(label, secrets)
        if (SGR_REMNANT.containsMatchIn(scrubbed)) return theme.render(Tone.LABEL, ShellRedact.MASK)
        return theme.render(Tone.LABEL, VERSION_CLAIM.replace(scrubbed, "build"))
    }

    fun beginLine(label: String, theme: Theme, secrets: Collection<String> = emptyList()): String =
        "transfer started: ${safeLabel(label, theme, secrets)}"

    fun endLine(label: String, theme: Theme, secrets: Collection<String> = emptyList()): String =
        "transfer finished: ${safeLabel(label, theme, secrets)}"

    /** One bounded status line; `?` stands for an unknown or invalid total. */
    fun statusLine(
        snapshot: ProgressSnapshot,
        label: String,
        theme: Theme,
        secrets: Collection<String> = emptyList(),
    ): String {
        val amount = snapshot.totalBytes?.let { "${snapshot.bytes}/$it" } ?: "${snapshot.bytes} bytes"
        val percent = snapshot.percent?.let { "$it%" } ?: "?"
        return "$amount $percent ${snapshot.rateBps} B/s ${safeLabel(label, theme, secrets)}"
    }
}

/**
 * Thin driver joining the two pure sides. It owns only injected clocks and the
 * last-paint timestamp; all sampling lives in [ProgressSampler] and all text
 * shaping in [ProgressPainter].
 *
 * Painting is capped at [MIN_PAINT_MS] (~10 Hz). A TTY redraw is emitted only
 * when [Theme.interactive] is true, using a carriage return rather than an ESC
 * sequence. Plain output has exactly two lines: begin and end; intermediate
 * updates advance the sampler but write nothing.
 */
class ProgressRenderer(
    private val now: () -> Long,
    private val sampler: ProgressSampler = ProgressSampler(),
    private val minPaintMs: Long = MIN_PAINT_MS,
) {
    private var lastPaintMs = -1L

    fun begin(
        label: String,
        theme: Theme,
        secrets: Collection<String> = emptyList(),
        out: (String) -> Unit,
    ) {
        lastPaintMs = -1L
        sampler.reset()
        out(ProgressPainter.beginLine(label, theme, secrets))
    }

    /** Feed one progress callback; returns true only when a redraw was emitted. */
    fun update(
        bytes: Long,
        label: String,
        theme: Theme,
        totalBytes: Long? = null,
        secrets: Collection<String> = emptyList(),
        out: (String) -> Unit,
    ): Boolean {
        val at = now()
        val snapshot = sampler.sample(at, bytes, totalBytes)
        if (!theme.interactive) return false
        if (lastPaintMs >= 0L && at - lastPaintMs < minPaintMs) return false
        lastPaintMs = at
        out(ProgressPainter.REDRAW + ProgressPainter.statusLine(snapshot, label, theme, secrets))
        return true
    }

    fun end(
        label: String,
        theme: Theme,
        secrets: Collection<String> = emptyList(),
        out: (String) -> Unit,
    ) {
        val line = ProgressPainter.endLine(label, theme, secrets)
        out(if (theme.interactive) ProgressPainter.REDRAW + line else line)
        lastPaintMs = -1L
        sampler.reset()
    }

    companion object {
        const val MIN_PAINT_MS: Long = 100L
    }
}
