package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE tests for the redaction choke point. Every value below is synthetic;
 * no live token, pin or ticket is used or asserted in clear text.
 */
class ShellRedactTest {
    private val fp = "0123456789abcdef".repeat(4) // exactly 64 hex chars

    @Test
    fun `mask matches the one shot diagnostic form`() {
        assertEquals("<redacted>", ShellRedact.MASK)
    }

    @Test
    fun `plain text passes through`() {
        assertEquals("hello world", ShellRedact.scrub("hello world", emptyList()))
        assertEquals("get /peer list", ShellRedact.scrub("get /peer list", listOf("not-present")))
    }

    @Test
    fun `blank input stays blank`() {
        assertEquals("", ShellRedact.scrub("", listOf("secret")))
        assertEquals("   ", ShellRedact.scrub("   ", listOf("secret")))
        assertEquals("", ShellRedact.scrub("\u0000\u001B\n", emptyList()))
    }

    @Test
    fun `registered secrets are masked at every occurrence`() {
        val secret = "tok_9f8e7d6c"
        val out = ShellRedact.scrub("use $secret then $secret", listOf(secret))
        assertEquals("use ${ShellRedact.MASK} then ${ShellRedact.MASK}", out)
        assertFalse(out.contains(secret))
    }

    @Test
    fun `longest secret wins over its prefixes`() {
        val out = ShellRedact.scrub("tok_abcdef", listOf("tok", "tok_abc", "tok_abcdef"))
        assertEquals(ShellRedact.MASK, out)
    }

    @Test
    fun `longest secret wins when a shorter one is embedded`() {
        val out = ShellRedact.scrub("abcTOKENxyz", listOf("TOKEN", "abcTOKENxyz"))
        assertEquals(ShellRedact.MASK, out)
    }

    @Test
    fun `empty control only and blank secrets are ignored`() {
        assertEquals("abc", ShellRedact.scrub("abc", listOf("", "\u001B\u0000", "   ", "\t")))
    }

    @Test
    fun `secrets are matched literally not as regex`() {
        val out = ShellRedact.scrub("a.b aXb", listOf("a.b"))
        assertEquals("${ShellRedact.MASK} aXb", out)
    }

    @Test
    fun `download ticket token field is masked even when unregistered`() {
        val token = "LIVE-TOKEN-9f8e7d6c"
        val uri = "flit://get?h=10.0.0.7&p=53317&s=1&f=$fp&t=$token&a=desk"
        val out = ShellRedact.scrub(uri, emptyList())
        assertFalse(out.contains(token))
        assertTrue(out.contains("t=${ShellRedact.MASK}"))
        assertTrue(out.contains(ShellRedact.shortFp(fp)))
        assertFalse(out.contains(fp))
    }

    @Test
    fun `registered ticket uri is masked whole before field rewriting`() {
        val token = "LIVE-TOKEN-9f8e7d6c"
        val uri = "flit://get?h=10.0.0.7&p=53317&s=1&f=$fp&t=$token"
        val out = ShellRedact.scrub("paste $uri done", setOf(uri))
        assertEquals("paste ${ShellRedact.MASK} done", out)
        assertFalse(out.contains(uri))
        assertFalse(out.contains(token))
    }

    @Test
    fun `token field boundary is respected`() {
        assertEquals("?t=${ShellRedact.MASK}", ShellRedact.scrub("?t=abc123", emptyList()))
        assertEquals("&t=${ShellRedact.MASK}", ShellRedact.scrub("&t=abc123", emptyList()))
        assertEquals("at=abc123", ShellRedact.scrub("at=abc123", emptyList()))
        assertEquals("tt=abc123", ShellRedact.scrub("tt=abc123", emptyList()))
    }

    @Test
    fun `64 hex pin is shortened to twelve chars`() {
        val out = ShellRedact.scrub("pin=$fp", emptyList())
        assertEquals("pin=${fp.take(12)}", out)
        assertEquals(12, out.length - "pin=".length)
    }

    @Test
    fun `bare long hex run is shortened`() {
        val out = ShellRedact.scrub(fp, emptyList())
        assertEquals(fp.take(12), out)
        assertEquals(12, out.length)
    }

    @Test
    fun `long hex run embedded in a word is shortened`() {
        val out = ShellRedact.scrub("x${fp}y", emptyList())
        assertEquals("x${fp.take(12)}y", out)
    }

    @Test
    fun `registered hex key is fully masked rather than shortened`() {
        val out = ShellRedact.scrub("key=$fp", setOf(fp))
        assertEquals("key=${ShellRedact.MASK}", out)
        assertFalse(out.contains(fp.take(12)))
    }

    @Test
    fun `control bytes are removed`() {
        val out = ShellRedact.scrub("a\u001B[31mb\u0007c\n\td", emptyList())
        assertEquals("a[31mbcd", out)
        assertTrue(out.none { it.isISOControl() })
    }

    @Test
    fun `control bytes cannot split a registered secret`() {
        val secret = "s3cr3t"
        val out = ShellRedact.scrub("s3\u0000cr\u001B3t", setOf(secret))
        assertEquals(ShellRedact.MASK, out)
        assertFalse(out.contains(secret))
    }

    @Test
    fun `over long input is bounded`() {
        val huge = "z".repeat(20_000)
        val out = ShellRedact.scrub(huge, emptyList())
        assertTrue(out.length <= 4096)
        assertTrue(out.length < huge.length)
        assertEquals("z".repeat(4096), out)
    }

    @Test
    fun `secret beyond the bound is dropped and secret inside is masked`() {
        val input = "EARLY-TOKEN" + "x".repeat(20_000) + "LATE-TOKEN"
        val out = ShellRedact.scrub(input, listOf("EARLY-TOKEN", "LATE-TOKEN"))
        assertFalse(out.contains("EARLY-TOKEN"))
        assertFalse(out.contains("LATE-TOKEN"))
        assertTrue(out.contains(ShellRedact.MASK))
        assertTrue(out.length <= 4096)
    }

    @Test
    fun `shortFp returns at most twelve chars`() {
        assertEquals("0123456789ab", ShellRedact.shortFp(fp))
        assertEquals(12, ShellRedact.shortFp(fp).length)
        assertEquals("abc", ShellRedact.shortFp("abc"))
        assertEquals("", ShellRedact.shortFp(""))
        assertEquals("abcdefghijkl", ShellRedact.shortFp("ab\u001Bcdefghijklmn"))
        assertTrue(ShellRedact.shortFp(fp).none { it.isISOControl() })
    }

    @Test
    fun `scrub never introduces an escape byte`() {
        val out = ShellRedact.scrub("plain text with no secrets", emptyList())
        assertFalse(out.contains('\u001B'))
    }

    @Test
    fun `scrub is idempotent`() {
        val token = "tok_1234"
        val line = "flit://get?f=$fp&t=$token echo $token \u001B[0m"
        val once = ShellRedact.scrub(line, setOf(token))
        assertEquals(once, ShellRedact.scrub(once, setOf(token)))
    }

    @Test
    fun `mixed hostile line keeps no secret or full pin`() {
        val token = "LIVE-TOKEN-9f8e7d6c"
        val raw = "get flit://get?h=10.0.0.2&p=53317&s=1&f=$fp&t=$token pin=$fp token=$token \u0007"
        val out = ShellRedact.scrub(raw, setOf(token, fp))
        assertFalse(out.contains(token))
        assertFalse(out.contains(fp))
        assertTrue(out.contains("t=${ShellRedact.MASK}"))
        assertTrue(out.none { it.isISOControl() })
    }
}
