package app.flit.share

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Bearer-token mechanics only: no sockets, no clock, no host state. The
 * alphabet/length lock is what makes a minted token safe to put in a URL and
 * what the wire gate uses to reject junk before doing any crypto.
 */
class DownloadTokenTest {

    @Test
    fun `mint produces a 22-char base64url token and is unique`() {
        val minted = List(256) { DownloadToken.mint() }
        assertEquals(DownloadToken.CHARS, minted.first().length)
        assertTrue(minted.all(DownloadToken::valid), "minted tokens must satisfy valid()")
        assertEquals(minted.size, minted.toSet().size, "a mint must never repeat")
        assertTrue(minted.all { it.none { c -> c == '+' || c == '/' || c == '=' } })
    }

    @Test
    fun `valid accepts strong tokens spanning the whole base64url alphabet`() {
        val base = "Ab09-_Ab09-_Ab09-_Ab09"
        assertTrue(DownloadToken.valid(base), "mixed alphabet base")
        assertTrue(DownloadToken.valid("ZYXWVUTSRQPONMLKJIHGFE"), "uppercase token")
        assertTrue(DownloadToken.valid("9876543210-_abcdefghij"), "digits and mixed token")
        // Every legal character is accepted inside an otherwise strong token.
        for (c in ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_')) {
            assertTrue(DownloadToken.valid(base.replaceRange(0, 1, c.toString())), "char=$c")
        }
    }

    @Test
    fun `valid refuses weak tokens even when they have the right length`() {
        for (bad in listOf(
            "a", "1", "s3cret", "12345678901",
            "A".repeat(22),             // one distinct character
            "ab".repeat(11),            // two distinct characters
            "A".repeat(11) + "a".repeat(11),
        )) {
            assertFalse(DownloadToken.valid(bad), "token=$bad")
        }
    }

    @Test
    fun `valid refuses wrong lengths and out-of-alphabet characters`() {
        for (bad in listOf(
            "",
            "A".repeat(21),
            "A".repeat(23),
            "+" + "A".repeat(21),   // standard base64, not url-safe
            "/" + "A".repeat(21),
            "=" + "A".repeat(21),   // padded base64
            "." + "A".repeat(21),
            " " + "A".repeat(21),
            "\u0000" + "A".repeat(21),
            "é" + "A".repeat(21),
        )) {
            assertFalse(DownloadToken.valid(bad), "token=$bad")
        }
    }

    @Test
    fun `same is exact equality and false for anything blank`() {
        val a = DownloadToken.mint()
        assertTrue(DownloadToken.same(a, a))
        assertTrue(DownloadToken.same(a, String(a.toCharArray())))
        for (other in listOf(
            a.replaceRange(0, 1, if (a[0] == 'A') "B" else "A"),
            a.replaceRange(11, 12, if (a[11] == 'A') "B" else "A"),
            a.replaceRange(DownloadToken.CHARS - 1, DownloadToken.CHARS, if (a.last() == 'A') "B" else "A"),
            a.dropLast(1),
            a + "A",
        )) {
            assertFalse(DownloadToken.same(a, other), "must not match $other")
        }
        assertFalse(DownloadToken.same(null, a))
        assertFalse(DownloadToken.same(a, null))
        assertFalse(DownloadToken.same(null, null))
        assertFalse(DownloadToken.same("", ""))
        assertFalse(DownloadToken.same("   ", a))
        assertFalse(DownloadToken.same(a, "\t"))
    }

    @Test
    fun `same does not compare by prefix or length alone`() {
        val prefix = "AbCdEfGhIjKlMnOpQrSt"
        val u = prefix + "Uv"
        val v = prefix + "Wx"
        assertTrue(DownloadToken.same(u, u))
        assertFalse(DownloadToken.same(u, v), "a shared 20-char prefix is not equality")
        assertFalse(DownloadToken.same("A".repeat(22), "A".repeat(21)))
    }
}
