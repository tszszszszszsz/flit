package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShellLineTest {

    @Test
    fun `blank and whitespace-only lines produce no tokens`() {
        assertEquals(emptyList(), ShellLine.tokenize(""))
        assertEquals(emptyList(), ShellLine.tokenize("   "))
        assertEquals(emptyList(), ShellLine.tokenize("\t \t"))
    }

    @Test
    fun `leading hash comments produce no tokens`() {
        assertEquals(emptyList(), ShellLine.tokenize("# comment here"))
        assertEquals(emptyList(), ShellLine.tokenize("   # indented comment"))
        assertEquals(emptyList(), ShellLine.tokenize("\t# tab comment"))
    }

    @Test
    fun `plain whitespace separated tokens`() {
        assertEquals(listOf("get", "a.txt", "42"), ShellLine.tokenize("get  a.txt\t42"))
    }

    @Test
    fun `leading and trailing separators are dropped`() {
        assertEquals(listOf("a", "b"), ShellLine.tokenize("   a   b   "))
    }

    @Test
    fun `single quotes are fully literal`() {
        // shell input: echo 'a\b $HOME "x"'
        assertEquals(
            listOf("echo", "a\\b \$HOME \"x\""),
            ShellLine.tokenize("echo 'a\\b \$HOME \"x\"'"),
        )
        // a backslash cannot escape the closing single quote
        assertEquals(listOf("ab\\"), ShellLine.tokenize("'ab\\'"))
    }

    @Test
    fun `double quotes handle escaped quote backslash and dollar`() {
        // shell input: "a\"b\\c\$d"  ->  a"b\c$d
        assertEquals(
            listOf("a\"b\\c\$d"),
            ShellLine.tokenize("\"a\\\"b\\\\c\\\$d\""),
        )
        // a single quote inside double quotes stays literal
        assertEquals(listOf("it's"), ShellLine.tokenize("\"it's\""))
    }

    @Test
    fun `no variable expansion happens anywhere`() {
        // shell input: echo $HOME "$HOME" \$HOME 'x$HOME'
        assertEquals(
            listOf("echo", "\$HOME", "\$HOME", "\$HOME", "x\$HOME"),
            ShellLine.tokenize("echo \$HOME \"\$HOME\" \\\$HOME 'x\$HOME'"),
        )
    }

    @Test
    fun `pipes and glob characters stay literal`() {
        assertEquals(listOf("a", "|", "b", "*.txt"), ShellLine.tokenize("a | b *.txt"))
        assertEquals(listOf("a|b"), ShellLine.tokenize("a|b"))
        assertEquals(listOf("?", "[abc]"), ShellLine.tokenize("? [abc]"))
    }

    @Test
    fun `empty quoted segments produce empty tokens`() {
        assertEquals(listOf("a", "", "b", "", "c"), ShellLine.tokenize("a '' b \"\" c"))
        assertEquals(listOf(""), ShellLine.tokenize("''"))
        assertEquals(listOf(""), ShellLine.tokenize("\"\""))
    }

    @Test
    fun `adjacent quoted and bare segments concatenate`() {
        assertEquals(listOf("abcdefgh"), ShellLine.tokenize("ab'cd'ef\"gh\""))
    }

    @Test
    fun `an escaped separator stays inside the token`() {
        assertEquals(listOf("a b"), ShellLine.tokenize("a\\ b"))
        assertEquals(listOf("a\tb"), ShellLine.tokenize("a\\\tb"))
    }

    @Test
    fun `unterminated single quote is rejected`() {
        assertEquals(emptyList(), ShellLine.tokenize("echo 'abc"))
    }

    @Test
    fun `unterminated double quote is rejected`() {
        assertEquals(emptyList(), ShellLine.tokenize("echo \"abc"))
    }

    @Test
    fun `a trailing backslash is rejected`() {
        assertEquals(emptyList(), ShellLine.tokenize("echo abc\\"))
        assertEquals(emptyList(), ShellLine.tokenize("\"abc\\"))
    }

    @Test
    fun `over-long input is rejected while the limit itself is accepted`() {
        val atLimit = "x".repeat(ShellLine.MAX_LINE_LENGTH)
        assertEquals(listOf(atLimit), ShellLine.tokenize(atLimit))
        assertEquals(emptyList(), ShellLine.tokenize(atLimit + "x"))
        assertTrue(ShellLine.tokenize("a".repeat(100_000)).isEmpty())
    }

    @Test
    fun `a hash inside a token is literal not a comment`() {
        assertEquals(listOf("echo", "a#b", "#tail"), ShellLine.tokenize("echo a#b #tail"))
    }

    @Test
    fun `control bytes inside tokens are preserved`() {
        val ctrl = "\u0001"
        assertEquals(listOf("a${ctrl}b"), ShellLine.tokenize("a${ctrl}b"))
        assertEquals(listOf("x${ctrl}y"), ShellLine.tokenize("\"x${ctrl}y\""))
        val esc = "\u001b[31m"
        assertEquals(listOf(esc), ShellLine.tokenize(esc))
    }
}
