package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PURE tests for the peer views: no socket, clock, environment or terminal.
 * Every fingerprint below is synthetic. The tests pin the exact PLAIN layout,
 * the 12-character redaction default, the bounded empty/ambiguous states and
 * the fact that `findBegin` prints the caller's real deadline.
 *
 * The edge cases here cover hostile field content (control bytes, URI schemes,
 * absolute/home paths, ticket-token fields and 64-hex runs), exact deadline
 * values, the interactivity gate on a full fingerprint, ambiguous/no-echo paths
 * and a whole-surface PLAIN scan for version, tag, ESC and full-pin leakage.
 */
class PeerViewsTest {

    private val fullFp = "0123456789abcdef".repeat(4)
    private val otherFp = "fedcba9876543210".repeat(4)
    private val columns = Regex("  +")

    private fun peer(
        fingerprint: String = fullFp,
        alias: String = "desk",
        ip: String = "192.168.1.7",
        port: Int = 53317,
        tls: Boolean = true,
        deviceType: String? = "phone",
        version: String = "VERSION-9.9.9",
        provenance: PinProvenance = PinProvenance.UNVERIFIED_ANNOUNCE,
    ): DiscoveredPeer = DiscoveredPeer(
        fingerprint = fingerprint,
        alias = alias,
        ip = ip,
        port = port,
        tls = tls,
        deviceType = deviceType,
        version = version,
        firstSeenMs = 1_000L,
        lastSeenMs = 2_000L,
        provenance = provenance,
    )

    private fun lines(block: ((String) -> Unit) -> Unit): List<String> {
        val collected = ArrayList<String>()
        block { collected.add(it) }
        return collected
    }

    private fun detailRow(label: String, value: String): String =
        "  " + label.padEnd(11) + "  " + value

    /** Alias slot of a roster/ambiguous row, independent of column spacing. */
    private fun aliasField(row: String): String =
        row.trim().split(columns)[0].substringAfter(". ", "").trim()

    @Test
    fun `roster prints a numbered bounded table with short fingerprints under plain`() {
        val other = peer(
            fingerprint = otherFp,
            alias = "phone",
            ip = "192.168.1.9",
            tls = false,
            provenance = PinProvenance.STORED,
        )
        val rendered = lines { PeerViews.roster(listOf(peer(), other), Theme.PLAIN, it) }
        assertEquals(
            listOf(
                "Nearby devices (2)",
                "  1. desk  192.168.1.7:53317  fp=0123456789ab  tls unverified",
                "  2. phone  192.168.1.9:53317  fp=fedcba987654",
            ),
            rendered,
        )
        assertFalse(rendered.any { it.contains(fullFp) })
    }

    @Test
    fun `roster never emits a full pin a version claim or an escape under plain`() {
        val text = lines { PeerViews.roster(listOf(peer()), Theme.PLAIN, it) }.joinToString("\n")
        assertFalse(text.contains(fullFp))
        assertFalse(text.contains("9.9.9"))
        assertFalse(text.contains("VERSION"))
        assertFalse(text.contains("flit://"))
        assertFalse(text.contains("\u001B"))
        assertTrue(text.contains("0123456789ab"))
    }

    @Test
    fun `hostile alias fields are sanitized before rendering`() {
        val rendered = lines {
            PeerViews.roster(listOf(peer(alias = "a\u001B[31m flit://get?t=tok_abc /tmp/x")), Theme.PLAIN, it)
        }
        val text = rendered.joinToString("\n")
        assertFalse(text.contains("\u001B"))
        assertFalse(text.contains("flit://"))
        assertFalse(text.contains("tok_abc"))
        assertFalse(text.contains("/tmp/x"))
        assertEquals("?", aliasField(rendered[1]), "expected a fixed placeholder for a URI-like alias")
    }

    @Test
    fun `a bare ticket token field in a peer field is rejected`() {
        val rendered = lines {
            PeerViews.roster(listOf(peer(alias = "note?t=LIVE-TOKEN", ip = "x&t=abc")), Theme.PLAIN, it)
        }
        val text = rendered.joinToString("\n")
        assertFalse(text.contains("LIVE-TOKEN"))
        assertFalse(text.contains("?t="))
        assertFalse(text.contains("&t="))
        assertEquals("?", aliasField(rendered[1]))
        assertEquals("?:53317", rendered[1].trim().split(columns)[1])
    }

    @Test
    fun `detail pins field layout and short fingerprint by default`() {
        val rendered = lines { PeerViews.detail(peer(), false, Theme.PLAIN, it) }
        assertEquals(
            listOf(
                "Peer detail",
                detailRow("alias", "desk"),
                detailRow("endpoint", "192.168.1.7:53317"),
                detailRow("transport", "LAN TLS"),
                detailRow("device", "phone"),
                detailRow("fingerprint", "0123456789ab"),
                detailRow("trust", "unverified"),
            ),
            rendered,
        )
        assertFalse(rendered.any { it.contains(fullFp) })
    }

    @Test
    fun `full fingerprint is shown only when explicitly requested on a terminal`() {
        val plainFull = lines { PeerViews.detail(peer(), true, Theme.PLAIN, it) }.joinToString("\n")
        assertFalse(plainFull.contains(fullFp), "PLAIN must never carry a full 64-hex pin")
        assertTrue(plainFull.contains(detailRow("fingerprint", "0123456789ab")))
        assertFalse(plainFull.contains("\u001B"))

        val terminal = Theme(colors = true, interactive = true)
        val ttyFull = lines { PeerViews.detail(peer(), true, terminal, it) }.joinToString("\n")
        assertTrue(ttyFull.contains(fullFp), "explicit fullFp on a tty must reveal the full pin")

        val noColorTty = Theme(colors = false, interactive = true)
        val noColorFull = lines { PeerViews.detail(peer(), true, noColorTty, it) }.joinToString("\n")
        assertTrue(noColorFull.contains(fullFp), "fullFp is gated on interactivity, not colour")
        assertFalse(noColorFull.contains("\u001B"))
    }

    @Test
    fun `detail handles absent device non tls transport and typed provenance`() {
        val rendered = lines {
            PeerViews.detail(
                peer(deviceType = null, tls = false, provenance = PinProvenance.TYPED),
                false,
                Theme.PLAIN,
                it,
            )
        }
        assertEquals(detailRow("transport", "LAN"), rendered[3])
        assertEquals(detailRow("device", "?"), rendered[4])
        assertEquals(detailRow("trust", "typed"), rendered[6])
    }

    @Test
    fun `empty prints four bounded guidance lines with no escape`() {
        val rendered = lines(PeerViews::empty)
        assertEquals(4, rendered.size)
        val text = rendered.joinToString("\n")
        for (token in listOf("serve", "host", "hidden", "find --wait 8")) {
            assertTrue(text.contains(token), "empty guidance missing $token")
        }
        assertFalse(text.contains("\u001B"))
        assertFalse(text.contains("flit://"))
    }

    @Test
    fun `ambiguous lists candidates with short fingerprints and never a full pin`() {
        val rendered = lines {
            PeerViews.ambiguous(listOf(peer(), peer(otherFp, alias = "phone")), it)
        }
        assertEquals(
            listOf(
                "Multiple peers match that selector.",
                "Refine the selector and try again:",
                "  1. desk  0123456789ab",
                "  2. phone  fedcba987654",
            ),
            rendered,
        )
        assertFalse(rendered.any { it.contains(fullFp) })
        assertFalse(rendered.any { it.contains("\u001B") })
    }

    @Test
    fun `findBegin prints the supplied deadline not a fixed wait`() {
        for (wait in listOf(0L, 250L, 3_000L, 30_000L)) {
            val rendered = lines { PeerViews.findBegin(wait, Theme.PLAIN, it) }
            assertEquals(1, rendered.size)
            assertTrue(rendered[0].contains("$wait ms"), "missing $wait ms in ${rendered[0]}")
            assertFalse(rendered[0].contains("\u001B"))
            assertTrue(rendered[0].contains("listen-only, no announce, no register"))
        }
        val shortWait = lines { PeerViews.findBegin(250L, Theme.PLAIN, it) }[0]
        assertFalse(shortWait.contains("8000"), "a 250 ms find must not print the fixed 8 s deadline")
    }

    @Test
    fun `findResult renders the same roster or empty guidance`() {
        val one = lines { PeerViews.findResult(listOf(peer()), Theme.PLAIN, it) }
        assertEquals("Find finished: 1 peer.", one[0])
        assertEquals("Nearby devices (1)", one[1])
        assertEquals("  1. desk  192.168.1.7:53317  fp=0123456789ab  tls unverified", one[2])

        val none = lines { PeerViews.findResult(emptyList(), Theme.PLAIN, it) }
        assertEquals("Find finished: 0 peers.", none[0])
        assertEquals(5, none.size)
        assertEquals("No nearby devices yet.", none[1])
        assertFalse(none.any { it.contains("\u001B") })
    }

    @Test
    fun `no view emits a token uri path version claim or escape under plain`() {
        val p = peer()
        val all = ArrayList<String>()
        all.addAll(lines { PeerViews.roster(listOf(p), Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.detail(p, false, Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.detail(p, true, Theme.PLAIN, it) })
        all.addAll(lines(PeerViews::empty))
        all.addAll(lines { PeerViews.ambiguous(listOf(p), it) })
        all.addAll(lines { PeerViews.findBegin(250L, Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.findResult(listOf(p), Theme.PLAIN, it) })

        val text = all.joinToString("\n")
        for (forbidden in listOf("9.9.9", "VERSION", "flit://", "\u001B", fullFp, "/tmp/", "?t=")) {
            assertFalse(text.contains(forbidden), "leaked $forbidden")
        }
    }

    // ---- Edge cases -------------------------------------------------------

    @Test
    fun `c0 c1 and del control bytes in peer fields never reach plain output`() {
        val controls = "\u0000\u0001\u0007\u0008\u000B\u001B\u001F\u007F\u0080\u0085\u009F"
        val p = peer(
            alias = "a${controls}b",
            ip = "192.168.1.7$controls",
            deviceType = "ph${controls}one",
        )
        val all = ArrayList<String>()
        all.addAll(lines { PeerViews.roster(listOf(p), Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.detail(p, false, Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.detail(p, true, Theme.PLAIN, it) })
        assertTrue(all.isNotEmpty())
        for (line in all) {
            assertTrue(line.none { it.isISOControl() }, "a raw control byte survived in: $line")
        }
        assertFalse(all.joinToString("\n").contains("\u001B"))
    }

    @Test
    fun `uri schemes absolute paths home paths tokens and long hex collapse to one placeholder`() {
        val shapes = listOf(
            "flit://get?t=BEARER",
            "https://evil.invalid/a",
            "http://evil.invalid",
            "file:///etc/passwd",
            "ftp://host/x",
            "//host/share",
            "/etc/passwd",
            "~/private/key",
            "note?t=BEARER",
            "note&t=BEARER",
            "AB".repeat(32), // a 64-hex pin-shaped run
        )
        for (shape in shapes) {
            val rendered = lines { PeerViews.roster(listOf(peer(alias = shape)), Theme.PLAIN, it) }
            assertEquals(2, rendered.size)
            assertEquals("?", aliasField(rendered[1]), "alias was not sanitized: $shape")
            val text = rendered.joinToString("\n")
            assertFalse(text.contains("://"), "URI leaked for $shape")
            assertFalse(text.contains("BEARER"), "token leaked for $shape")
            assertFalse(text.contains("/etc"), "path leaked for $shape")
            assertFalse(text.contains("~"), "home path leaked for $shape")
        }
    }

    @Test
    fun `absolute path in ip or device field is sanitized in roster and detail`() {
        val p = peer(ip = "/etc/passwd", deviceType = "~/private")
        val all = ArrayList<String>()
        all.addAll(lines { PeerViews.roster(listOf(p), Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.detail(p, false, Theme.PLAIN, it) })
        val text = all.joinToString("\n")
        assertFalse(text.contains("/etc/passwd"))
        assertFalse(text.contains("~/private"))
        assertFalse(text.contains("/etc"))
        assertFalse(text.contains("~"))
        assertTrue(text.contains("?:53317"))
    }

    @Test
    fun `findBegin prints every supplied deadline verbatim including eight seconds`() {
        val waits = listOf(0L, 1L, 250L, 1_000L, 8_000L, 30_000L, 60_000L, Long.MAX_VALUE)
        for (wait in waits) {
            val rendered = lines { PeerViews.findBegin(wait, Theme.PLAIN, it) }
            assertEquals(1, rendered.size)
            assertEquals(
                "Listening for peers ($wait ms, listen-only, no announce, no register)...",
                rendered[0],
            )
            assertFalse(rendered[0].contains("\u001B"))
        }
        val short = lines { PeerViews.findBegin(250L, Theme.PLAIN, it) }[0]
        assertFalse(short.contains("8000"), "a 250 ms find printed the fixed 8 s deadline")
        val eight = lines { PeerViews.findBegin(8_000L, Theme.PLAIN, it) }[0]
        assertTrue(eight.contains("8000 ms"), "the real 8 s deadline must print when supplied")
    }

    @Test
    fun `findBegin keeps the exact wait on a colour theme too`() {
        val rendered = lines { PeerViews.findBegin(12_345L, Theme(true, true), it) }
        assertEquals(1, rendered.size)
        assertTrue(rendered[0].contains("12345 ms"))
        assertFalse(rendered[0].contains("8000"))
        assertTrue(rendered[0].startsWith("\u001B["))
        assertTrue(rendered[0].endsWith("\u001B[0m"))
    }

    @Test
    fun `full fingerprint visibility is gated on interactive theme not on colour`() {
        val themes = mapOf(
            "plain" to Theme.PLAIN,
            "colorNonInteractive" to Theme(true, false),
            "noColorInteractive" to Theme(false, true),
            "colorInteractive" to Theme(true, true),
        )
        assertEquals(64, fullFp.length)
        for ((name, theme) in themes) {
            val text = lines { PeerViews.detail(peer(), true, theme, it) }.joinToString("\n")
            assertEquals(theme.interactive, text.contains(fullFp), "full pin visibility wrong for $name")
            if (!theme.interactive) {
                assertTrue(text.contains("0123456789ab"), "short pin missing for $name")
            }
        }
    }

    @Test
    fun `an interactive theme without explicit fullFp still shortens the pin`() {
        val tty = Theme(true, true)
        val text = lines { PeerViews.detail(peer(), false, tty, it) }.joinToString("\n")
        assertFalse(text.contains(fullFp))
        assertTrue(text.contains("0123456789ab"))
        val plainText = lines { PeerViews.detail(peer(), false, Theme.PLAIN, it) }.joinToString("\n")
        assertFalse(plainText.contains(fullFp))
    }

    @Test
    fun `a malformed fingerprint collapses to the placeholder even with fullFp on a tty`() {
        val malformed = listOf(
            "01234567\u001B[31m://x",
            "0123456789ab/../../x",
            "flit://get?t=BEARER",
            "\u0000\u0001\u0002",
        )
        for (fp in malformed) {
            for (theme in listOf(Theme.PLAIN, Theme(true, true))) {
                val text = lines { PeerViews.detail(peer(fingerprint = fp), true, theme, it) }
                    .joinToString("\n")
                assertTrue(text.contains("?"), "expected placeholder for $fp")
                assertFalse(text.contains("://"))
                assertFalse(text.contains("BEARER"))
                if (!theme.colors) assertFalse(text.contains("\u001B"))
            }
        }
    }

    @Test
    fun `ambiguous candidates are sanitized and no selector token or full pin is echoed`() {
        val candidates = listOf(
            peer(alias = "flit://get?t=BEARER_9 /tmp/x\u001B[31m"),
            peer(fingerprint = otherFp, alias = "a\u0000b"),
        )
        val rendered = lines { PeerViews.ambiguous(candidates, it) }
        assertEquals(4, rendered.size)
        assertEquals("Multiple peers match that selector.", rendered[0])
        assertEquals("Refine the selector and try again:", rendered[1])
        assertEquals("?", aliasField(rendered[2]))
        val text = rendered.joinToString("\n")
        assertFalse(text.contains("BEARER_9"))
        assertFalse(text.contains("flit://"))
        assertFalse(text.contains("/tmp/x"))
        assertFalse(text.contains(fullFp))
        assertFalse(text.contains(otherFp))
        assertFalse(text.contains("manual@"))
        assertFalse(text.contains("\u001B"))

        val none = lines { PeerViews.ambiguous(emptyList(), it) }
        assertEquals(2, none.size, "no candidates means only the two fixed guidance lines")
    }

    @Test
    fun `roster with no peers prints only the bounded zero heading`() {
        val rendered = lines { PeerViews.roster(emptyList(), Theme.PLAIN, it) }
        assertEquals(listOf("Nearby devices (0)"), rendered)
        assertFalse(rendered[0].contains("\u001B"))
    }

    @Test
    fun `no plain view emits a version tag full pin uri path token or escape`() {
        val hostile = peer(
            alias = "flit://get?t=BEARER_77 /tmp/x\u001B[31m",
            deviceType = "~/secret\u0000",
            version = "v0.3.1+tag code 4",
        )
        val all = ArrayList<String>()
        all.addAll(lines {
            PeerViews.roster(listOf(hostile, peer(fingerprint = fullFp.uppercase())), Theme.PLAIN, it)
        })
        all.addAll(lines { PeerViews.detail(hostile, false, Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.detail(hostile, true, Theme.PLAIN, it) })
        all.addAll(lines(PeerViews::empty))
        all.addAll(lines { PeerViews.ambiguous(listOf(hostile), it) })
        all.addAll(lines { PeerViews.findBegin(250L, Theme.PLAIN, it) })
        all.addAll(lines { PeerViews.findResult(listOf(hostile), Theme.PLAIN, it) })

        val text = all.joinToString("\n")
        for (forbidden in listOf(
            fullFp, fullFp.uppercase(), otherFp,
            "9.9.9", "VERSION", "v0.3.1", "0.3.1", "+tag", "code 4",
            "flit://", "https://", "file://", "/tmp/", "/etc/", "~/",
            "BEARER", "?t=", "&t=",
            "\u001B", "\u0000", "\u007F", "\u0080", "\u009F",
        )) {
            assertFalse(text.contains(forbidden), "leaked $forbidden")
        }
    }
}
