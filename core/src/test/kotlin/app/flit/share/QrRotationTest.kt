package app.flit.share

import com.google.zxing.LuminanceSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Focused pin for the ZXing `LuminanceSource.rotateCounterClockwise` contract.
 * `Qr.rotateGray` counts clockwise steps, so one CCW step must equal three CW
 * steps; a one-step call mirrors the image and breaks composed rotations.
 */
class QrRotationTest {

    @Test
    fun `GraySource counter-clockwise is three clockwise steps, not one`() {
        val w = 3
        val h = 2
        val src = byteArrayOf(1, 2, 3, 4, 5, 6)

        val ccw = GraySource(src, w, h).rotateCounterClockwise()
        assertEquals(h, ccw.width)
        assertEquals(w, ccw.height)
        assertContentEquals(Qr.rotateGray(src, w, h, 3).first, ccw.matrix)
        assertFalse(
            ccw.matrix.contentEquals(Qr.rotateGray(src, w, h, 1).first),
            "a clockwise step is not the contract",
        )
    }

    @Test
    fun `four counter-clockwise steps restore the original pixels`() {
        val size = 160
        val uri = QrAdd(ip = "192.168.1.10", port = 53317, fingerprint = "AABBCCDD").uri()
        val gray = Qr.gray(Qr.encode(uri, size))

        var source: LuminanceSource = GraySource(gray, size, size)
        repeat(4) { source = source.rotateCounterClockwise() }

        assertEquals(size, source.width)
        assertEquals(size, source.height)
        assertContentEquals(gray, source.matrix)
    }

    @Test
    fun `counter-clockwise then one clockwise step decodes the original code`() {
        val size = 200
        val uri = QrAdd(ip = "10.0.0.7", port = 53317, fingerprint = "0123456789ABCDEF").uri()
        val gray = Qr.gray(Qr.encode(uri, size))

        val ccw = GraySource(gray, size, size).rotateCounterClockwise()
        val (back, w, h) = Qr.rotateGray(ccw.matrix, ccw.width, ccw.height, 1)

        assertEquals(uri, Qr.decodeGray(back, w, h))
    }
}
