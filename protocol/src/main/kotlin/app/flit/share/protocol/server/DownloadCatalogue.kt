package app.flit.share.protocol.server

import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.model.DownloadListResponse
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The whole host-side filesystem boundary for the download feature. Pure:
 * no Android, no ktor, no sockets — just a directory, a bounded listing and
 * a re-checked open. Sharing is flat on purpose: no separators are accepted,
 * so a client can never name a subpath, a symlink or `..`.
 */
object DownloadCatalogue {
    const val MAX_FILES = 20
    const val MAX_FILE_BYTES = 256L * 1024 * 1024
    const val MAX_NAME_CHARS = 255

    /** Encode-and-check ceiling for a list answer before it goes on the wire. */
    const val MAX_LIST_BYTES = 64 * 1024

    /**
     * Resolve a single component below [root], or null for anything that is
     * not a plain regular file fully confined to the share. Every check is
     * repeated at open time: a rename or a swapped-in symlink between list
     * and fetch must not turn a shared row into a path traversal.
     */
    fun confined(root: Path, rawName: String): Path? {
        val name = rawName.trim()
        if (name.isEmpty() || name.length > MAX_NAME_CHARS) return null
        if (name.any { it.isISOControl() }) return null
        // Flat share: a separator never reaches resolve(), so no relative
        // component — including `..` — can escape the directory.
        if (name.contains('/') || name.contains('\\')) return null
        if (name == "..") return null
        val relative = runCatching { Path.of(name) }.getOrNull() ?: return null
        if (relative.isAbsolute) return null

        val base = root.toAbsolutePath().normalize()
        val path = base.resolve(relative).normalize()
        if (path == base || !path.startsWith(base)) return null

        // NOFOLLOW_LINKS only covers the leaf; walk every parent component
        // between the share root and this file as well.
        var parent = path.parent
        while (parent != null && parent != base) {
            if (Files.isSymbolicLink(parent)) return null
            parent = parent.parent
        }
        if (Files.isSymbolicLink(path)) return null
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        return path
    }

    /** Stable id: first 32 hex chars of SHA-256 over the normalized relative path. */
    fun idFor(relative: String): String {
        val normalized = normalizeRelative(relative)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(normalized.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }.take(32)
    }

    /**
     * Bounded, deterministic catalogue. Sorted by id so two hosts with the
     * same files answer byte-for-byte the same list. Every entry excluded
     * from the answer increments [DownloadListResponse.omitted], including
     * the ones past [MAX_FILES]; no refusal ever reveals why an entry was
     * skipped (that would echo names/paths the caller has no grant for).
     */
    fun list(root: Path): DownloadListResponse {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return DownloadListResponse(emptyList())
        }
        val rows = ArrayList<DownloadFile>()
        var omitted = 0
        runCatching {
            Files.newDirectoryStream(root).use { stream ->
                for (p in stream) {
                    val name = p.fileName?.toString()
                    if (name == null || skippedName(name) || Files.isSymbolicLink(p)) {
                        omitted++
                        continue
                    }
                    if (rows.size >= MAX_FILES) {
                        omitted++
                        continue
                    }
                    val row = runCatching { scan(root, name) }.getOrNull()
                    if (row == null) omitted++ else rows += row
                }
            }
        }
        rows.sortBy { it.id }
        return DownloadListResponse(rows, omitted)
    }

    /**
     * Look the id up in a FRESH list, re-confine the row's name and only then
     * open with NOFOLLOW_LINKS. The row's digest was computed by [list] over
     * these same bytes; the route verifies it again while reading.
     */
    fun open(root: Path, id: String): InputStream? {
        val row = list(root).files.firstOrNull { it.id == id } ?: return null
        val path = confined(root, row.fileName) ?: return null
        return runCatching { Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
    }

    private fun skippedName(name: String): Boolean =
        name.isEmpty() || name.startsWith(".") ||
            name.endsWith(".part") || name.endsWith(".part.token") || name.endsWith(".pieces")

    private fun normalizeRelative(raw: String): String = raw.trim()
        .replace('\\', '/')
        .split('/')
        .filter { it.isNotEmpty() && it != "." && it != ".." }
        .joinToString("/")

    /**
     * Open a row already derived from a catalogue snapshot. Re-confining the
     * row's own name at open time keeps the TOCTOU check; re-listing (and
     * re-hashing up to 20 × 256 MiB) on every fetch is not needed for that.
     * The route verifies the streamed bytes against the row digest again.
     */
    fun openRow(root: Path, row: DownloadFile): InputStream? {
        val path = confined(root, row.fileName) ?: return null
        return runCatching { Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
    }

    private fun scan(root: Path, name: String): DownloadFile? {
        val path = confined(root, name) ?: return null
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_FILE_BYTES) return null
                md.update(buf, 0, n)
            }
        }
        return DownloadFile(
            id = idFor(name),
            fileName = name,
            size = total,
            sha256 = md.digest().joinToString("") { "%02x".format(it) },
        )
    }
}
