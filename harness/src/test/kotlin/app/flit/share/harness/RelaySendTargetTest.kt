package app.flit.share.harness

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure validation for the one-shot relay send route. The relay address becomes
 * the peer address; the receiver fingerprint is both the pairing hint and the
 * default TLS anchor. No socket is opened and no value is echoed.
 */
class RelaySendTargetTest {

    private val fp = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
    private val other = "FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210"

    @Test
    fun directTargetIsUnchanged() {
        val target = relaySendTarget(fp, "127.0.0.1:53318", null)
        assertEquals("127.0.0.1", target?.ip)
        assertEquals(53318, target?.port)
        assertTrue(target?.tls == true)
        assertEquals(fp, target?.relayFor)
        assertEquals(fp, target?.expectServerFp)
    }

    @Test
    fun explicitFingerprintOverridesTheDefaultAnchor() {
        val target = relaySendTarget(fp.lowercase(), "relay.example:8443", other)
        assertEquals(fp, target?.relayFor, "the target is folded to canonical form")
        assertEquals(other, target?.expectServerFp)
    }

    @Test
    fun nonCanonicalFingerprintIsRefused() {
        assertNull(relaySendTarget("not-a-fingerprint", "127.0.0.1:53318", null))
        assertNull(relaySendTarget(fp.drop(1), "127.0.0.1:53318", null))
        assertNull(relaySendTarget("flit://t=CANARY", "127.0.0.1:53318", null))
    }

    @Test
    fun badRelayAddressIsRefusedBeforeAnyByte() {
        assertNull(relaySendTarget(fp, "127.0.0.1", null))
        assertNull(relaySendTarget(fp, "127.0.0.1:bad", null))
        assertNull(relaySendTarget(fp, "127.0.0.1:0", null))
        assertNull(relaySendTarget(fp, "127.0.0.1:70000", null))
        assertNull(relaySendTarget(fp, " :53318", null))
    }
}
