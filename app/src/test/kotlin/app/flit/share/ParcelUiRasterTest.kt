package app.flit.share

import java.util.Base64
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pure JVM pins for the app-side parcel render policy. No Compose, camera or
 * file I/O: only the chosen raster and the exact `Qr.encode`/`Qr.gray`/
 * `Qr.decodeGray` round-trip the show card relies on.
 *
 * The frames below are built in the canonical `FLITPARCEL1.1.<...>` grammar at
 * the real wire ceiling: a 512-byte (MAX_CHUNK_BYTES) base64 chunk, full-length
 * hex fingerprints and a long parcel id. That is the dense shape which failed
 * at the old 240 px raster; the show card must pick a ladder raster that
 * decodes it back to the identical string.
 */
class ParcelUiRasterTest {

    /** One maximum-density frame string, in canonical wire grammar. */
    private fun maxPayloadFrame(index: Int): String {
        val b64 = Base64.getEncoder()
        val parcelId = "parcel-${index.toString().padStart(4, '0')}-" + "x".repeat(40)
        // Fixed seeds keep the test deterministic; varied bytes give the QR
        // encoder the same dense module pattern real envelope bytes produce.
        val sha = ByteArray(32).also { Random(1000L + index).nextBytes(it) }
        val signerFp = "AB".repeat(32)
        val recipientFp = "CD".repeat(32)
        val chunk = ByteArray(512).also { Random(2000L + index).nextBytes(it) }
        return listOf(
            "FLITPARCEL1",
            "1",
            b64.encodeToString(parcelId.toByteArray(Charsets.UTF_8)),
            "1",
            "4",
            "512",
            "2048",
            b64.encodeToString(sha),
            b64.encodeToString(signerFp.toByteArray(Charsets.UTF_8)),
            b64.encodeToString(recipientFp.toByteArray(Charsets.UTF_8)),
            b64.encodeToString(chunk),
            "00000000",
        ).joinToString(".")
    }

    @Test
    fun `max-payload frames decode at the chosen raster`() {
        val frames = (0 until 4).map(::maxPayloadFrame)
        assertTrue(frames.all { it.length >= 900 }, "frames must be dense enough to reproduce the defect")

        val raster = chooseParcelFrameRaster(frames)
        assertTrue(raster in PARCEL_FRAME_RASTERS_PX.toSet(), "raster must come from the escalation ladder")

        frames.forEach { frame ->
            assertEquals(
                frame,
                Qr.decodeGray(Qr.gray(Qr.encode(frame, raster)), raster, raster),
                "frame must survive the exact app render path at the chosen $raster px raster",
            )
        }
    }

    @Test
    fun `the whole set is proved at one raster, never a mix`() {
        val frames = listOf(
            maxPayloadFrame(0),
            maxPayloadFrame(1),
            maxPayloadFrame(2),
        )
        val raster = chooseParcelFrameRaster(frames)
        assertEquals(
            frames.size,
            frames.count { Qr.decodeGray(Qr.gray(Qr.encode(it, raster)), raster, raster) == it },
            "every frame is rendered and decoded at the same set-wide raster",
        )
    }

    @Test
    fun `an empty set has no raster to prove`() {
        try {
            chooseParcelFrameRaster(emptyList())
            error("empty frame set must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message?.contains("no frames") == true)
        }
    }
}
