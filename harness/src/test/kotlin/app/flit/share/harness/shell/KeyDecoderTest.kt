package app.flit.share.harness.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeyDecoderTest {

    private fun bytes(vararg codes: Int): ByteArray = ByteArray(codes.size) { codes[it].toByte() }

    private fun carriedCode(key: Key): Int = when (key) {
        is Key.Printable -> key.code
        is Key.Ignored -> key.code
        else -> -1
    }

    @Test
    fun `printable ascii bytes become printable keys`() {
        val result = KeyDecoder.parse(bytes(0x20, 0x41, 0x7A, 0x7E), DecoderState.Idle)
        assertEquals(
            listOf(Key.Printable(32), Key.Printable(65), Key.Printable(122), Key.Printable(126)),
            result.keys,
        )
        assertEquals(DecoderState.Idle, result.state)
    }

    @Test
    fun `high bytes 128 through 255 are printable not ignored`() {
        val input = ByteArray(128) { (128 + it).toByte() }
        val expected = (128..255).map { Key.Printable(it) }
        assertEquals(expected, KeyDecoder.parse(input, DecoderState.Idle).keys)
    }

    @Test
    fun `backspace maps byte 8 and byte 127`() {
        val result = KeyDecoder.parse(bytes(0x08, 0x7F), DecoderState.Idle)
        assertEquals(listOf(Key.Backspace, Key.Backspace), result.keys)
        assertEquals(DecoderState.Idle, result.state)
    }

    @Test
    fun `enter maps carriage return and line feed`() {
        val result = KeyDecoder.parse(bytes(0x0D, 0x0A), DecoderState.Idle)
        assertEquals(listOf(Key.Enter, Key.Enter), result.keys)
    }

    @Test
    fun `tab maps byte 9`() {
        assertEquals(listOf(Key.Tab), KeyDecoder.parse(bytes(0x09), DecoderState.Idle).keys)
    }

    @Test
    fun `ctrl c and ctrl d map bytes 3 and 4`() {
        val result = KeyDecoder.parse(bytes(0x03, 0x04), DecoderState.Idle)
        assertEquals(listOf(Key.CtrlC, Key.CtrlD), result.keys)
    }

    @Test
    fun `unmapped control bytes are ignored with their original code`() {
        val mapped = setOf(0x03, 0x04, 0x08, 0x09, 0x0A, 0x0D, 0x1B, 0x7F)
        val controls = (0..31).filter { it !in mapped }
        val input = ByteArray(controls.size) { controls[it].toByte() }
        assertEquals(controls.map { Key.Ignored(it) }, KeyDecoder.parse(input, DecoderState.Idle).keys)
    }

    @Test
    fun `escape bracket A in one buffer produces up`() {
        val result = KeyDecoder.parse(bytes(0x1B, 0x5B, 0x41), DecoderState.Idle)
        assertEquals(listOf(Key.Up), result.keys)
        assertEquals(DecoderState.Idle, result.state)
    }

    @Test
    fun `escape bracket B in one buffer produces down`() {
        val result = KeyDecoder.parse(bytes(0x1B, 0x5B, 0x42), DecoderState.Idle)
        assertEquals(listOf(Key.Down), result.keys)
        assertEquals(DecoderState.Idle, result.state)
    }

    @Test
    fun `up sequence split across three buffers carries state through`() {
        val first = KeyDecoder.parse(bytes(0x1B), DecoderState.Idle)
        assertEquals(emptyList(), first.keys)
        assertEquals(DecoderState.EscSeen, first.state)

        val second = KeyDecoder.parse(bytes(0x5B), first.state)
        assertEquals(emptyList(), second.keys)
        assertEquals(DecoderState.CsiSeen, second.state)

        val third = KeyDecoder.parse(bytes(0x41), second.state)
        assertEquals(listOf(Key.Up), third.keys)
        assertEquals(DecoderState.Idle, third.state)
    }

    @Test
    fun `down sequence split at the bracket carries state through`() {
        val first = KeyDecoder.parse(bytes(0x1B, 0x5B), DecoderState.Idle)
        assertEquals(emptyList(), first.keys)
        assertEquals(DecoderState.CsiSeen, first.state)

        val second = KeyDecoder.parse(bytes(0x42), first.state)
        assertEquals(listOf(Key.Down), second.keys)
        assertEquals(DecoderState.Idle, second.state)
    }

    @Test
    fun `byte at a time input keeps text and a split arrow sequence in order`() {
        val input = bytes(0x68, 0x69, 0x1B, 0x5B, 0x41, 0x21) // hi<up>!
        var state: DecoderState = DecoderState.Idle
        val keys = ArrayList<Key>()
        for (code in input) {
            val result = KeyDecoder.parse(byteArrayOf(code), state)
            keys.addAll(result.keys)
            state = result.state
        }
        assertEquals(
            listOf(Key.Printable(0x68), Key.Printable(0x69), Key.Up, Key.Printable(0x21)),
            keys,
        )
        assertEquals(DecoderState.Idle, state)
    }

    @Test
    fun `bare escape before a printable emits escape then the printable`() {
        val result = KeyDecoder.parse(bytes(0x1B, 0x61), DecoderState.Idle)
        assertEquals(listOf(Key.Esc, Key.Printable(0x61)), result.keys)
        assertEquals(DecoderState.Idle, result.state)
    }

    @Test
    fun `two escapes emit one escape and keep the second pending`() {
        val first = KeyDecoder.parse(bytes(0x1B, 0x1B), DecoderState.Idle)
        assertEquals(listOf(Key.Esc), first.keys)
        assertEquals(DecoderState.EscSeen, first.state)

        val second = KeyDecoder.parse(bytes(0x5B, 0x42), first.state)
        assertEquals(listOf(Key.Down), second.keys)
        assertEquals(DecoderState.Idle, second.state)
    }

    @Test
    fun `unknown csi byte is ignored and the next byte is printable again`() {
        val result = KeyDecoder.parse(bytes(0x1B, 0x5B, 0x35, 0x7E), DecoderState.Idle)
        assertEquals(listOf(Key.Ignored(0x35), Key.Printable(0x7E)), result.keys)
        assertEquals(DecoderState.Idle, result.state)
    }

    @Test
    fun `escape inside an incomplete csi sequence stays a decoded escape`() {
        val result = KeyDecoder.parse(bytes(0x1B, 0x5B, 0x1B), DecoderState.Idle)
        assertEquals(listOf(Key.Esc), result.keys)
        assertEquals(DecoderState.EscSeen, result.state)
        assertEquals(listOf(Key.Esc), KeyDecoder.flush(result.state))
    }

    @Test
    fun `flush of idle emits nothing`() {
        assertEquals(emptyList(), KeyDecoder.flush(DecoderState.Idle))
    }

    @Test
    fun `flush of escape seen emits exactly one escape`() {
        assertEquals(listOf(Key.Esc), KeyDecoder.flush(DecoderState.EscSeen))
    }

    @Test
    fun `flush of csi seen emits exactly one escape`() {
        assertEquals(listOf(Key.Esc), KeyDecoder.flush(DecoderState.CsiSeen))
    }

    @Test
    fun `an empty buffer emits no keys and preserves the incoming state`() {
        for (state in listOf(DecoderState.Idle, DecoderState.EscSeen, DecoderState.CsiSeen)) {
            val result = KeyDecoder.parse(byteArrayOf(), state)
            assertEquals(emptyList(), result.keys)
            assertEquals(state, result.state)
        }
    }

    @Test
    fun `parse is total over all 256 byte values in every state`() {
        val states = listOf(DecoderState.Idle, DecoderState.EscSeen, DecoderState.CsiSeen)
        for (state in states) {
            for (code in 0..255) {
                val result = KeyDecoder.parse(byteArrayOf(code.toByte()), state)
                assertTrue(result.state in states, "bad state for code $code in $state: ${result.state}")
            }
        }
    }

    @Test
    fun `no decoded key carries byte 27 in any state or flush result`() {
        val states = listOf(DecoderState.Idle, DecoderState.EscSeen, DecoderState.CsiSeen)
        for (state in states) {
            for (code in 0..255) {
                val keys = KeyDecoder.parse(byteArrayOf(code.toByte()), state).keys +
                    KeyDecoder.flush(state)
                keys.forEach { key ->
                    assertTrue(carriedCode(key) != 27, "byte 27 leaked from $code in $state: $key")
                }
            }
        }
    }

    @Test
    fun `parse is deterministic and leaves the input bytes untouched`() {
        val input = bytes(0x1B, 0x5B, 0x41, 0x62)
        val snapshot = input.copyOf()
        val first = KeyDecoder.parse(input, DecoderState.Idle)
        val second = KeyDecoder.parse(input, DecoderState.Idle)
        assertTrue(input.contentEquals(snapshot))
        assertEquals(first, second)
    }
}
