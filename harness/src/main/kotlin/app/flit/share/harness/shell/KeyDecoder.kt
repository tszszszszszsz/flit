package app.flit.share.harness.shell

/**
 * One decoded key event. [Printable] and [Ignored] carry the original byte
 * value widened to 0..255, with no sign extension.
 *
 * Byte 27 is never carried by a key: a lone escape is [Esc], and an escape
 * inside an unrecognised sequence is emitted as [Esc] as well. Nothing here
 * holds a terminal escape byte in a code field, so decoded keys can be passed
 * to plain-text sinks without injecting a control sequence.
 */
sealed interface Key {
    data class Printable(val code: Int) : Key
    data object Backspace : Key
    data object Enter : Key
    data object Tab : Key
    data object Esc : Key
    data object Up : Key
    data object Down : Key
    data object CtrlC : Key
    data object CtrlD : Key
    data class Ignored(val code: Int) : Key
}

/**
 * State carried between [KeyDecoder.parse] calls. [EscSeen] means an ESC byte
 * was the last byte read; [CsiSeen] means ESC `[` was read and the sequence is
 * still awaiting its final byte.
 */
sealed interface DecoderState {
    data object Idle : DecoderState
    data object EscSeen : DecoderState
    data object CsiSeen : DecoderState
}

/** Keys produced by one buffer and the state to hand to the next call. */
data class ParseResult(val keys: List<Key>, val state: DecoderState)

/**
 * Pure byte-to-key decoder. It reads only its arguments: no terminal, clock,
 * environment or process state is consulted, and the input bytes are not
 * modified. Every value from 0 to 255 is defined in every state.
 */
object KeyDecoder {
    private const val ESC = 0x1B
    private const val CSI = 0x5B // '['
    private const val CSI_A = 0x41
    private const val CSI_B = 0x42
    private const val BS = 0x08
    private const val DEL = 0x7F
    private const val CR = 0x0D
    private const val LF = 0x0A
    private const val TAB = 0x09
    private const val CTRL_C = 0x03
    private const val CTRL_D = 0x04

    /**
     * Decode one buffer starting from [state]. A sequence may end exactly at
     * the buffer boundary: the returned [ParseResult.state] carries the
     * pending escape into the next call.
     */
    fun parse(bytes: ByteArray, state: DecoderState): ParseResult {
        val keys = ArrayList<Key>(bytes.size)
        var current = state
        for (raw in bytes) {
            val code = raw.toInt() and 0xFF
            when (current) {
                DecoderState.Idle -> current = fromIdle(code, keys)

                DecoderState.EscSeen -> when (code) {
                    CSI -> current = DecoderState.CsiSeen
                    // A second escape completes the first; the new one stays pending.
                    ESC -> keys.add(Key.Esc)
                    else -> {
                        keys.add(Key.Esc)
                        current = fromIdle(code, keys)
                    }
                }

                DecoderState.CsiSeen -> when (code) {
                    CSI_A -> {
                        keys.add(Key.Up)
                        current = DecoderState.Idle
                    }
                    CSI_B -> {
                        keys.add(Key.Down)
                        current = DecoderState.Idle
                    }
                    // Abandon the partial CSI; the new escape starts a sequence.
                    ESC -> {
                        keys.add(Key.Esc)
                        current = DecoderState.EscSeen
                    }
                    else -> {
                        keys.add(Key.Ignored(code))
                        current = DecoderState.Idle
                    }
                }
            }
        }
        return ParseResult(keys, current)
    }

    /**
     * Keys still owed when input ends. One dangling escape produces exactly
     * one [Key.Esc], whether the escape alone was seen or an incomplete CSI
     * sequence followed it. [DecoderState.Idle] owes nothing.
     */
    fun flush(state: DecoderState): List<Key> = when (state) {
        DecoderState.Idle -> emptyList()
        DecoderState.EscSeen, DecoderState.CsiSeen -> listOf(Key.Esc)
    }

    /** Handle one non-ESC byte from the idle state and return the next state. */
    private fun fromIdle(code: Int, keys: MutableList<Key>): DecoderState {
        when (code) {
            ESC -> return DecoderState.EscSeen
            BS, DEL -> keys.add(Key.Backspace)
            CR, LF -> keys.add(Key.Enter)
            TAB -> keys.add(Key.Tab)
            CTRL_C -> keys.add(Key.CtrlC)
            CTRL_D -> keys.add(Key.CtrlD)
            in 0x20..0x7E, in 0x80..0xFF -> keys.add(Key.Printable(code))
            else -> keys.add(Key.Ignored(code))
        }
        return DecoderState.Idle
    }
}
