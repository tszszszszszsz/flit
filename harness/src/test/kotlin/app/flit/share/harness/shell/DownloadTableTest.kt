package app.flit.share.harness.shell

import app.flit.share.protocol.model.DownloadFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE tests for the numbered download table and its selection seams: no socket,
 * clock, environment or terminal. All ids, digests and names are synthetic.
 *
 * The layout is pinned byte-for-byte under PLAIN, and a whole-surface scan checks
 * that no full pin, token, flit URI, version/tag claim or ESC reaches a sink. The
 * colour case asserts that stripping SGR yields the same bytes as PLAIN and that
 * no peer-supplied cell is ever wrapped in an SGR sequence.
 */
class DownloadTableTest {

    private val digest = "abcdef0123456789".repeat(4)
    private val opaqueId = "0123456789abcdef0123456789abcdef"
    private val sgr = Regex("\u001B\\[[0-9;]*m")

    private fun file(
        id: String = opaqueId,
        name: String = "report.bin",
        size: Long = 1_024L,
        sha256: String = digest,
    ): DownloadFile = DownloadFile(id = id, fileName = name, size = size, sha256 = sha256)

    private fun lines(block: ((String) -> Unit) -> Unit): List<String> {
        val collected = ArrayList<String>()
        block { collected.add(it) }
        return collected
    }

    @Test
    fun `plain rendering pins the header and one-based numbered rows`() {
        val rendered = lines { DownloadTable.render(listOf(file(), file("fedcba9876543210fedcba9876543210", "notes.txt", 512L)), Theme.PLAIN, it) }
        assertEquals(
            listOf(
                "  # ID                               SIZE      SHA256       NAME",
                "  1 0123456789abcdef0123456789abcdef   1.0 KiB abcdef012345 report.bin",
                "  2 fedcba9876543210fedcba9876543210     512 B abcdef012345 notes.txt",
            ),
            rendered,
        )
    }

    @Test
    fun `empty catalogue emits one fixed line with no header or numbering`() {
        assertEquals(listOf("(no files shared)"), lines { DownloadTable.render(emptyList(), Theme.PLAIN, it) })
    }

    @Test
    fun `opaque id is printed verbatim but the digest is always shortened`() {
        val rendered = lines { DownloadTable.render(listOf(file()), Theme.PLAIN, it) }.joinToString("\n")
        assertTrue(rendered.contains(opaqueId))
        assertTrue(rendered.contains("abcdef012345"))
        assertFalse(rendered.contains(digest), "full 64-hex digest reached the sink")
    }

    @Test
    fun `hostile peer fields are sanitized before any sink`() {
        val rendered = lines {
            DownloadTable.render(
                listOf(
                    file(
                        id = digest,
                        name = "release-v9.9.9\u001B[31m../etc/passwd?t=LIVE-TOKEN",
                        sha256 = "zz-not-a-digest",
                    ),
                ),
                Theme.PLAIN,
                it,
            )
        }
        val text = rendered.joinToString("\n")
        assertFalse(text.contains("\u001B"))
        assertFalse(text.contains("LIVE-TOKEN"))
        assertFalse(text.contains("?t="))
        assertFalse(text.contains("flit://"))
        assertFalse(text.contains("9.9.9"))
        assertFalse(text.contains("/etc/"))
        assertFalse(text.contains(digest))
        assertTrue(rendered.size == 2)
    }

    @Test
    fun `plain output carries no secret version tag full pin or escape`() {
        val rendered = lines {
            DownloadTable.render(
                listOf(
                    file(name = "flit-0.3.1.zip"),
                    file(id = "fedcba9876543210fedcba9876543210", name = "build-v0.3.2.bin"),
                ),
                Theme.PLAIN,
                it,
            )
        }
        val text = rendered.joinToString("\n")
        assertFalse(text.contains("0.3.1"))
        assertFalse(text.contains("0.3.2"))
        assertFalse(text.contains("VERSION"))
        assertFalse(text.contains(digest))
        assertFalse(text.contains("\u001B"))
        assertFalse(text.contains("flit://"))
    }

    @Test
    fun `colour styles only the header and row numbers and strips to plain bytes`() {
        val plain = lines { DownloadTable.render(listOf(file()), Theme.PLAIN, it) }
        val colored = lines { DownloadTable.render(listOf(file()), Theme(colors = true, interactive = true), it) }
        assertEquals(plain, colored.map { sgr.replace(it, "") })
        assertTrue(sgr.containsMatchIn(colored[0]), "header should carry the fixed heading style")
        assertTrue(sgr.containsMatchIn(colored[1]), "row number should carry its own style")
        assertFalse(colored[1].contains("$opaqueId\u001B"))
        assertFalse(colored[1].contains("$digest\u001B"))
    }

    @Test
    fun `row spec accepts single range list and all`() {
        assertEquals(RowSpecResult.One(2), DownloadTable.parseRowSpec("2", 5))
        assertEquals(RowSpecResult.Many(listOf(1, 3)), DownloadTable.parseRowSpec("1,3", 5))
        assertEquals(RowSpecResult.Many(listOf(2, 3, 4)), DownloadTable.parseRowSpec("2-4", 5))
        assertEquals(RowSpecResult.Many(listOf(1, 2, 4)), DownloadTable.parseRowSpec("1-2,4", 5))
        assertEquals(RowSpecResult.All, DownloadTable.parseRowSpec(" all ", 5))
    }

    @Test
    fun `row spec drops duplicates in first occurrence order`() {
        assertEquals(RowSpecResult.One(1), DownloadTable.parseRowSpec("1,1", 5))
        assertEquals(RowSpecResult.Many(listOf(3, 1, 2)), DownloadTable.parseRowSpec("3,1,2-3,1", 5))
    }

    @Test
    fun `row spec rejects every malformed form with the fixed refusal`() {
        val bad = listOf(
            "" to 5, "   " to 5, "0" to 5, "6" to 5, "-1" to 5, "+1" to 5,
            "1," to 5, ",1" to 5, "1,,2" to 5, "3-1" to 5, "1-" to 5,
            "abc" to 5, "1;2" to 5, "1-9" to 5, "2147483648" to 5,
            "1" to 0, "all" to 0, "1,".repeat(40) to 5,
        )
        bad.forEach { (spec, count) ->
            assertEquals(RowSpecResult.Bad, DownloadTable.parseRowSpec(spec, count), "accepted: '$spec' / $count")
        }
    }

    @Test
    fun `pick maps one-based rows to exact files and collapses duplicates`() {
        val files = listOf(file("a"), file("b"), file("c"))
        assertEquals(listOf(files[1], files[0]), DownloadTable.pick(files, listOf(2, 1, 2)))
        assertEquals(files, DownloadTable.pick(files, listOf(1, 2, 3)))
    }

    @Test
    fun `pick refuses empty or out of range selections before any request`() {
        val files = listOf(file("a"), file("b"))
        assertEquals(emptyList<DownloadFile>(), DownloadTable.pick(files, emptyList()))
        assertEquals(emptyList<DownloadFile>(), DownloadTable.pick(files, listOf(0)))
        assertEquals(emptyList<DownloadFile>(), DownloadTable.pick(files, listOf(3)))
        assertEquals(emptyList<DownloadFile>(), DownloadTable.pick(files, listOf(-1)))
        assertEquals(emptyList<DownloadFile>(), DownloadTable.pick(emptyList(), listOf(1)))
    }
}
