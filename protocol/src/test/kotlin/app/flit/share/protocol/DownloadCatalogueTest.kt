package app.flit.share.protocol

import app.flit.share.protocol.server.DownloadCatalogue
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The host filesystem boundary: nothing outside the share is reachable, no
 * name that looks like a path is accepted, symlinks are never followed and
 * every cap is enforced before a byte reaches the client.
 */
class DownloadCatalogueTest {

    private fun dir(): Path = Files.createTempDirectory("dl-catalogue")

    private fun file(root: Path, name: String, bytes: ByteArray): Path =
        Files.write(root.resolve(name), bytes)

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `only a plain regular file inside the share is confined`() {
        val root = dir()
        val good = file(root, "ok.bin", "hello".toByteArray())
        assertEquals(good, DownloadCatalogue.confined(root, "ok.bin"))

        val outside = file(dir(), "secret.bin", "secret".toByteArray())
        val refused = listOf(
            "",
            "   ",
            ".",
            "..",
            "../secret.bin",
            "sub/../ok.bin",
            "/etc/passwd",
            "sub\\secret.bin",
            "ok.bin/child",
            "bad\u0000name.bin",
            "bad\nname.bin",
            "missing.bin",
            "a".repeat(DownloadCatalogue.MAX_NAME_CHARS + 1),
        )
        for (raw in refused) {
            assertNull(DownloadCatalogue.confined(root, raw), "a name was confined: [$raw]")
        }
        // A directory and a path outside the root are not files we can serve.
        assertNull(DownloadCatalogue.confined(root, "subdir"))
        Files.createDirectory(root.resolve("subdir"))
        assertNull(DownloadCatalogue.confined(root, "subdir"))
        assertNull(DownloadCatalogue.confined(root, outside.fileName.toString()))
    }

    @Test
    fun `symlinks are refused both in the catalogue and at open`() {
        val root = dir()
        val elsewhere = dir()
        val secret = file(elsewhere, "secret.bin", "do not serve".toByteArray())
        val leaf = Files.createSymbolicLink(root.resolve("leaf.bin"), secret)
        val linkDir = Files.createSymbolicLink(root.resolve("linkdir"), elsewhere)

        assertNull(DownloadCatalogue.confined(root, "leaf.bin"))
        assertNull(DownloadCatalogue.confined(root, "linkdir"))
        val listed = DownloadCatalogue.list(root)
        assertTrue(listed.files.isEmpty(), "a symlink was listed")
        assertEquals(2, listed.omitted)
        // A forged id cannot reach the symlink: open re-derives the row from
        // a fresh list, which no longer contains it.
        assertNull(DownloadCatalogue.open(root, DownloadCatalogue.idFor("leaf.bin")))
        assertTrue(Files.isSymbolicLink(leaf) && Files.isSymbolicLink(linkDir))
    }

    @Test
    fun `the file cap and the name cap are bounded`() {
        val root = dir()
        repeat(25) { i -> file(root, "f%02d.bin".format(i), byteArrayOf(i.toByte())) }
        val listed = DownloadCatalogue.list(root)
        assertEquals(DownloadCatalogue.MAX_FILES, listed.files.size)
        // Exactly the 5 files past MAX_FILES are omitted.
        assertEquals(5, listed.omitted)
        assertTrue(listed.files.all { it.fileName.startsWith("f") })

        assertNull(
            DownloadCatalogue.confined(root, "x".repeat(DownloadCatalogue.MAX_NAME_CHARS + 1)),
            "a name past MAX_NAME_CHARS was confined",
        )
        assertEquals(64 * 1024, DownloadCatalogue.MAX_LIST_BYTES)
    }

    @Test
    fun `a file past the byte cap is skipped and counted as omitted`() {
        val root = dir()
        val huge = root.resolve("huge.bin")
        RandomAccessFile(huge.toFile(), "rw").use { it.setLength(DownloadCatalogue.MAX_FILE_BYTES + 1) }
        val listed = DownloadCatalogue.list(root)
        assertTrue(listed.files.isEmpty(), "an over-cap file was listed")
        assertEquals(1, listed.omitted)
    }

    @Test
    fun `ids are stable normalized digests and the list is sorted by them`() {
        val root = dir()
        val bytes = "abc".toByteArray()
        file(root, "b.bin", bytes)
        file(root, "a.bin", bytes)
        file(root, ".hidden", bytes)
        file(root, "work.part", bytes)
        file(root, "work.part.token", bytes)
        file(root, "work.pieces", bytes)

        val idA = DownloadCatalogue.idFor("a.bin")
        val idB = DownloadCatalogue.idFor("b.bin")
        assertEquals(32, idA.length)
        assertTrue(idA.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(idA, DownloadCatalogue.idFor("./a.bin"))
        assertEquals(idA, DownloadCatalogue.idFor("a.bin"))
        assertNotEquals(idA, idB)

        val listed = DownloadCatalogue.list(root)
        assertEquals(listOf(idA, idB).sorted(), listed.files.map { it.id })
        assertEquals(4, listed.omitted)
        listed.files.forEach { row ->
            assertEquals(3L, row.size)
            assertEquals(sha(bytes), row.sha256)
            assertEquals("application/octet-stream", row.fileType)
        }
        DownloadCatalogue.open(root, idA)!!.use { stream ->
            assertEquals("abc", String(stream.readBytes(), Charsets.UTF_8))
        }
        assertNull(DownloadCatalogue.open(root, "unknown-id"))
    }
}
