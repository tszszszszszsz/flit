package app.flit.share

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Download codes are untrusted routing instructions: they round-trip for the
 * two sides that already share the token, but any off-LAN host, bad port,
 * wrong-shaped pin, invalid token or extra field makes the whole code null.
 */
class DownloadCodeTest {

    private val lan = "192.168.100.80"
    private val fp = "B68ABD124F4062D9BD3459F981F7CF5514BC75372441798FA32B9A7364085E4A"
    private val token = "AbCdEfGhIjKlMnOpQrStUv" // 22 base64url chars

    private fun code(
        host: String = lan,
        port: Int = 53317,
        tls: Boolean = true,
        fingerprint: String = fp,
        token: String = this.token,
        alias: String? = null,
    ): DownloadCode = DownloadCode(host, port, tls, fingerprint, token, alias)

    /** Hand-built wire form so tampering tests are not limited to uri() output. */
    private fun wire(
        h: String = lan,
        p: String = "53317",
        s: String = "1",
        f: String = fp,
        t: String = token,
        a: String? = null,
        tail: String = "",
    ): String = buildString {
        append("flit://get?h=$h&p=$p&s=$s&f=$f&t=$t")
        if (a != null) append("&a=$a")
        append(tail)
    }

    @Test
    fun `uri roundtrip keeps every field and the literal shape`() {
        val c = code(alias = "Flit · M2101K7BNY")
        val uri = c.uri()
        assertEquals(
            "flit://get?h=192.168.100.80&p=53317&s=1&f=$fp&t=$token&a=Flit+%C2%B7+M2101K7BNY",
            uri,
        )
        assertEquals(c, DownloadCode.parse(uri))
        assertEquals("Flit · M2101K7BNY", DownloadCode.parse(uri)?.alias)
    }

    @Test
    fun `plain http code with no pin or alias roundtrips`() {
        val c = code(host = "10.0.0.7", port = 17_600, tls = false, fingerprint = "")
        val uri = c.uri()
        assertTrue(uri.contains("&s=0&f=&t="), uri)
        assertFalse(uri.contains("&a="), uri)
        assertEquals(c, DownloadCode.parse(uri))
    }

    @Test
    fun `unicode alias and an ipv6 zone survive url encoding`() {
        val c = code(host = "fe80::1%wlan0", alias = "Zoë's π ← ★")
        val uri = c.uri()
        assertTrue(uri.contains("h=fe80%3A%3A1%25wlan0"), uri)
        assertEquals(c, DownloadCode.parse(uri))
    }

    @Test
    fun `off-LAN hosts are refused before any code is returned`() {
        for (host in listOf(
            "8.8.8.8", "1.2.3.4", "0.0.0.0", "224.0.0.1", "172.32.0.1",
            "relay.example.org", "localhost", "2001:db8::1", "999.1.1.1",
            "10.0.0.1:53317", "",
        )) {
            assertNull(DownloadCode.parse(code(host = host).uri()), "host=$host")
        }
        // Tampering an otherwise good code cannot redirect the dial.
        assertNull(DownloadCode.parse(wire(h = "8.8.8.8")))
        assertNull(DownloadCode.parse(wire(h = "example.org")))
    }

    @Test
    fun `LAN literals including loopback and link-local are accepted`() {
        for (host in listOf("192.168.1.9", "10.0.0.7", "127.0.0.1", "169.254.42.7", "::1", "fd12:3456::1")) {
            val parsed = DownloadCode.parse(code(host = host).uri())
            assertEquals(host, parsed?.host, "host=$host")
        }
    }

    @Test
    fun `a wrong token or wrong-shaped pin is refused`() {
        assertNull(DownloadCode.parse(wire(t = "bad+token")))      // not base64url
        assertNull(DownloadCode.parse(wire(t = token.dropLast(1))))
        assertNull(DownloadCode.parse(wire(t = "=" + token.drop(1))))
        assertNull(DownloadCode.parse(wire(t = "a")))              // weak, even if short enough to type
        assertNull(DownloadCode.parse(wire(t = "A".repeat(22))))   // 22 chars, one distinct char
        assertNull(DownloadCode.parse(wire(t = "ab".repeat(11))))  // 22 chars, two distinct chars
        assertNull(DownloadCode.parse(wire(f = fp.dropLast(1))))
        assertNull(DownloadCode.parse(wire(f = "G" + fp.drop(1))))
        assertNull(DownloadCode.parse(wire(f = fp.take(32) + ":" + fp.takeLast(32))))
        assertNull(DownloadCode.parse(wire(s = "1", f = "")))     // TLS needs a pin
        // A tampered token is not silently accepted as the original code.
        val other = DownloadCode.parse(wire(t = "AaBbCcDdEeFfGgHhIiJjKk"))
        assertEquals("AaBbCcDdEeFfGgHhIiJjKk", other?.token)
        assertFalse(DownloadToken.same(token, other?.token))
    }

    @Test
    fun `bad ports schemes and missing fields are refused`() {
        for (p in listOf("0", "65536", "70000", "+1", "01", "12a", "", "99999999999999999999")) {
            assertNull(DownloadCode.parse(wire(p = p)), "port=$p")
        }
        for (s in listOf("2", "true", "", "01")) {
            assertNull(DownloadCode.parse(wire(s = s)), "scheme=$s")
        }
        assertNull(DownloadCode.parse("flit://get?h=$lan&p=53317&s=1&f=$fp"))
        assertNull(DownloadCode.parse("flit://get?h=$lan&p=53317&s=1&t=$token"))
        assertNull(DownloadCode.parse("flit://get?p=53317&s=1&f=$fp&t=$token"))
        assertNull(DownloadCode.parse("flit://get?h=$lan&s=1&f=$fp&t=$token"))
    }

    @Test
    fun `extra cloud account or repeated fields are not part of a code`() {
        assertNull(DownloadCode.parse(wire(tail = "&cloud=https://example.org")))
        assertNull(DownloadCode.parse(wire(tail = "&account=alice")))
        assertNull(DownloadCode.parse(wire(tail = "&u=alice")))
        assertNull(DownloadCode.parse(wire(tail = "&t=$token")))   // duplicate token
        assertNull(DownloadCode.parse(wire(tail = "&h=$lan")))     // duplicate host
        assertNull(DownloadCode.parse(wire(tail = "&")))
        assertNull(DownloadCode.parse(wire(tail = "&=x")))
    }

    @Test
    fun `malformed input and hostile lengths stay null`() {
        assertNull(DownloadCode.parse(""))
        assertNull(DownloadCode.parse("   "))
        assertNull(DownloadCode.parse("192.168.1.42:53317"))
        assertNull(DownloadCode.parse("flit://get"))
        assertNull(DownloadCode.parse("flit://add?v=1&ip=$lan&port=53317"))
        assertNull(DownloadCode.parse("https://get?h=$lan&p=53317&s=1&f=$fp&t=$token"))
        assertNull(DownloadCode.parse(wire(a = "A".repeat(129))))
        assertNull(DownloadCode.parse(wire(a = "bad%0Aalias")))
        assertNull(DownloadCode.parse(wire() + "\u0000"))
        assertNull(DownloadCode.parse(wire().padEnd(5000, 'x')))
    }

    @Test
    fun `surrounding whitespace is tolerated but inner junk is not`() {
        val c = code(alias = "Desk")
        assertEquals(c, DownloadCode.parse("  \n${c.uri()}\t "))
    }

    @Test
    fun `toString redacts the token and truncates the pin`() {
        val text = code(alias = "Desk").toString()
        assertFalse(text.contains(token), text)
        assertFalse(text.contains(fp), text)
        assertFalse(text.contains("flit://get"), text)
        assertFalse(text.contains("Desk"), text) // alias is optional metadata, not printed
        assertTrue(text.contains(fp.take(12)), text)
        assertTrue(text.contains("<redacted>"), text)
        assertTrue(text.contains(lan), text)
    }
}
