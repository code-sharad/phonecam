package com.phonecam.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class MediaTransformTest {
    private val identitySt = MediaTransform.identity()

    // Typical Android vertical flip from SurfaceTexture (y -> 1 - y)
    private val vFlipSt = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    // 90-degree axis-swapped SurfaceTexture matrix (e.g., Galaxy M56 Camera 0 BACK, sensorOrient=90)
    private val rot90St = floatArrayOf(
        0f, 1f, 0f, 0f,
        -1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        1f, 0f, 0f, 1f,
    )

    // 270-degree axis-swapped SurfaceTexture matrix (e.g., Galaxy M56 Camera 1 FRONT, sensorOrient=270)
    private val rot270St = floatArrayOf(
        0f, -1f, 0f, 0f,
        1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    // Exact stMatrix logged from Galaxy M56 Camera 0 (BACK, sensorOrient=90):
    // st=0.0,-1.0,0.0,0.0,-1.0,0.0,0.0,0.0,0.0,0.0,1.0,0.0,1.0,1.0,0.0,1.0
    private val m56BackSt = floatArrayOf(
        0f, -1f, 0f, 0f,
        -1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        1f, 1f, 0f, 1f,
    )

    // Non-unit sub-cropped 90-degree swapped matrix (simulates HAL FOV crop inside stMatrix)
    private val subCropRot90St = floatArrayOf(
        0f, 0.94f, 0f, 0f,
        -0.94f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0.97f, 0.03f, 0f, 1f,
    )

    private fun outDims(quality: String, rotation: Int): Pair<Int, Int> {
        val baseW = if (quality == "720") 1280 else 1920
        val baseH = if (quality == "720") 720 else 1080
        return if (rotation == 90 || rotation == 270) baseH to baseW else baseW to baseH
    }

    /**
     * Verifies that stepping +1 pixel right vs +1 pixel up in output space advances by the
     * EXACT same distance (strictly 1:1 square pixels) and orthogonally in physical camera pixels.
     */
    private fun assertSquarePixelsAndInBounds(
        label: String,
        camW: Int,
        camH: Int,
        stMatrix: FloatArray,
        sensorOrientation: Int,
        requestedRotation: Int,
        isFront: Boolean,
        mirrorFront: Boolean,
        outW: Int,
        outH: Int,
    ) {
        val res = MediaTransform.compute(
            camW = camW,
            camH = camH,
            stMatrix = stMatrix,
            sensorOrientation = sensorOrientation,
            requestedRotation = requestedRotation,
            isFront = isFront,
            mirrorFront = mirrorFront,
            outW = outW,
            outH = outH,
            scaleMode = MediaTransform.ScaleMode.COVER,
        )

        // Transform center and +1px steps in output space to physical camera buffer pixels
        val (cu, cv) = MediaTransform.transformPoint(res.cropMatrix, 0.5f, 0.5f)
        val (cbU, cbV) = MediaTransform.transformPoint(stMatrix, cu, cv)
        val cx = cbU * camW
        val cy = cbV * camH

        val (ru, rv) = MediaTransform.transformPoint(res.cropMatrix, 0.5f + 1f / outW, 0.5f)
        val (rbU, rbV) = MediaTransform.transformPoint(stMatrix, ru, rv)
        val dxX = rbU * camW - cx
        val dxY = rbV * camH - cy

        val (uu, uv) = MediaTransform.transformPoint(res.cropMatrix, 0.5f, 0.5f + 1f / outH)
        val (ubU, ubV) = MediaTransform.transformPoint(stMatrix, uu, uv)
        val dyX = ubU * camW - cx
        val dyY = ubV * camH - cy

        val lenX = hypot(dxX.toDouble(), dxY.toDouble())
        val lenY = hypot(dyX.toDouble(), dyY.toDouble())
        val dot = (dxX * dyX + dxY * dyY).toDouble()

        assertTrue("$label: non-zero step length ($lenX, $lenY)", lenX > 1e-4 && lenY > 1e-4)
        assertEquals("$label: pixel aspect ratio must be 1:1", 1.0, lenX / lenY, 1e-3)
        assertEquals("$label: axes must remain orthogonal", 0.0, dot / (lenX * lenY), 1e-3)

        // All 4 output corners must sample strictly inside [0, 1]^2 logical UV and buffer UV.
        val corners = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f)
        val eps = 1e-4f
        for ((ox, oy) in corners) {
            val (u, v) = MediaTransform.transformPoint(res.cropMatrix, ox, oy)
            assertTrue("$label: logical u=$u out of bounds for corner ($ox,$oy)", u in -eps..(1f + eps))
            assertTrue("$label: logical v=$v out of bounds for corner ($ox,$oy)", v in -eps..(1f + eps))
            val (bu, bv) = MediaTransform.transformPoint(stMatrix, u, v)
            assertTrue("$label: buffer u=$bu out of bounds for corner ($ox,$oy)", bu in -eps..(1f + eps))
            assertTrue("$label: buffer v=$bv out of bounds for corner ($ox,$oy)", bv in -eps..(1f + eps))
        }
    }

    @Test
    fun allStMatricesRotationsAndQualitiesPreserveSquarePixelsAndBounds() {
        val matrices = listOf(
            "identity" to identitySt,
            "vflip" to vFlipSt,
            "rot90" to rot90St,
            "rot270" to rot270St,
            "m56Back" to m56BackSt,
            "subCropRot90" to subCropRot90St,
        )
        val qualities = listOf("720", "1080")
        val rotations = listOf(0, 90, 180, 270)

        for ((name, st) in matrices) {
            for (quality in qualities) {
                val (camW, camH) = if (quality == "720") 1280 to 720 else 1920 to 1080
                for (rot in rotations) {
                    val (outW, outH) = outDims(quality, rot)
                    assertSquarePixelsAndInBounds(
                        label = "$name/$quality/rot=$rot/back",
                        camW = camW,
                        camH = camH,
                        stMatrix = st,
                        sensorOrientation = 90,
                        requestedRotation = rot,
                        isFront = false,
                        mirrorFront = false,
                        outW = outW,
                        outH = outH,
                    )
                    assertSquarePixelsAndInBounds(
                        label = "$name/$quality/rot=$rot/front-mirror",
                        camW = camW,
                        camH = camH,
                        stMatrix = st,
                        sensorOrientation = 270,
                        requestedRotation = rot,
                        isFront = true,
                        mirrorFront = true,
                        outW = outW,
                        outH = outH,
                    )
                }
            }
        }
    }

    @Test
    fun galaxyM56SwappedStMatrixUsesFullSensorFovAcrossAllRotations() {
        // Verified empirically on Galaxy M56: cam=1920x1080, rot90 stMatrix swaps axes into 1080x1920.
        // reqRot=0 (1920x1080 landscape) rotates 90 deg CW -> full 16:9 FOV (scale=1.0, zero crop, zero stretch).
        val land = MediaTransform.compute(
            camW = 1920,
            camH = 1080,
            stMatrix = rot90St,
            sensorOrientation = 90,
            requestedRotation = 0,
            isFront = false,
            mirrorFront = false,
            outW = 1920,
            outH = 1080,
        )
        assertTrue(land.isStSwapped)
        assertEquals(1080f, land.srcW, 0.5f)
        assertEquals(1920f, land.srcH, 0.5f)
        assertEquals(90, land.displayRotDeg)
        assertEquals(1.0f, land.scale, 1e-4f)

        val (u0, v0) = MediaTransform.transformPoint(land.cropMatrix, 0f, 0f)
        val (u1, v1) = MediaTransform.transformPoint(land.cropMatrix, 1f, 1f)
        assertEquals(1.0f, abs(u1 - u0), 1e-4f)
        assertEquals(1.0f, abs(v1 - v0), 1e-4f)

        // reqRot=90 (1080x1920 portrait) -> displayRotDeg=0, full-frame 9:16 (no double-rotate, scale=1.0)
        val port = MediaTransform.compute(
            camW = 1920,
            camH = 1080,
            stMatrix = rot90St,
            sensorOrientation = 90,
            requestedRotation = 90,
            isFront = false,
            mirrorFront = false,
            outW = 1080,
            outH = 1920,
        )
        assertEquals(0, port.displayRotDeg)
        assertEquals(1.0f, port.scale, 1e-4f)
        val (pu0, pv0) = MediaTransform.transformPoint(port.cropMatrix, 0f, 0f)
        val (pu1, pv1) = MediaTransform.transformPoint(port.cropMatrix, 1f, 1f)
        assertEquals(1.0f, abs(pu1 - pu0), 1e-4f)
        assertEquals(1.0f, abs(pv1 - pv0), 1e-4f)

        // reqRot=180 (1920x1080 flipped landscape) -> 270 deg, scale=1.0
        val land180 = MediaTransform.compute(1920, 1080, rot90St, 90, 180, false, false, 1920, 1080)
        assertEquals(270, land180.displayRotDeg)
        assertEquals(1.0f, land180.scale, 1e-4f)

        // reqRot=270 (1080x1920 flipped portrait) -> 180 deg, scale=1.0
        val port270 = MediaTransform.compute(1920, 1080, rot90St, 90, 270, false, false, 1080, 1920)
        assertEquals(180, port270.displayRotDeg)
        assertEquals(1.0f, port270.scale, 1e-4f)
    }

    @Test
    fun identityStMatrixAppliesRequestedRotationsFullFrame() {
        val port90 = MediaTransform.compute(
            camW = 1920,
            camH = 1080,
            stMatrix = identitySt,
            sensorOrientation = 0,
            requestedRotation = 90,
            isFront = false,
            mirrorFront = false,
            outW = 1080,
            outH = 1920,
        )
        assertFalse(port90.isStSwapped)
        assertEquals(90, port90.displayRotDeg)
        val (u0, v0) = MediaTransform.transformPoint(port90.cropMatrix, 0f, 0f)
        val (u1, v1) = MediaTransform.transformPoint(port90.cropMatrix, 1f, 1f)
        assertEquals(1.0f, abs(u1 - u0), 1e-4f)
        assertEquals(1.0f, abs(v1 - v0), 1e-4f)
    }

    @Test
    fun frontMirrorFlipsHorizontalAxisOnlyWithoutStretch() {
        for (st in listOf(identitySt, vFlipSt, rot90St, rot270St)) {
            for (rot in listOf(0, 90, 180, 270)) {
                val (outW, outH) = outDims("1080", rot)
                val normal = MediaTransform.compute(1920, 1080, st, 270, rot, isFront = true, mirrorFront = false, outW = outW, outH = outH)
                val mirrored = MediaTransform.compute(1920, 1080, st, 270, rot, isFront = true, mirrorFront = true, outW = outW, outH = outH)

                val nLeft = MediaTransform.transformPoint(normal.cropMatrix, 0.25f, 0.5f)
                val nRight = MediaTransform.transformPoint(normal.cropMatrix, 0.75f, 0.5f)
                val mLeft = MediaTransform.transformPoint(mirrored.cropMatrix, 0.25f, 0.5f)
                val mRight = MediaTransform.transformPoint(mirrored.cropMatrix, 0.75f, 0.5f)

                assertEquals(nRight.first, mLeft.first, 1e-4f)
                assertEquals(nRight.second, mLeft.second, 1e-4f)
                assertEquals(nLeft.first, mRight.first, 1e-4f)
                assertEquals(nLeft.second, mRight.second, 1e-4f)
            }
        }
    }

    @Test
    fun computeFitViewportPreservesAspectAndCenters() {
        // Landscape 16:9 inside portrait 1080x2400 preview surface
        val vp1 = MediaTransform.computeFitViewport(1920, 1080, 1080, 2400)
        assertEquals(0, vp1.x)
        assertEquals(1080, vp1.width)
        assertEquals(608, vp1.height)
        assertEquals((2400 - 608) / 2, vp1.y)

        // Portrait 9:16 inside wider 1200x1200 square surface
        val vp2 = MediaTransform.computeFitViewport(1080, 1920, 1200, 1200)
        assertEquals(0, vp2.y)
        assertEquals(1200, vp2.height)
        assertEquals(675, vp2.width)
        assertEquals((1200 - 675) / 2, vp2.x)
    }

    @Test
    fun mapNormalizedPointToBufferUvMapsCenterAndClampsBounds() {
        for (st in listOf(identitySt, vFlipSt, rot90St, rot270St)) {
            val res = MediaTransform.compute(1920, 1080, st, 90, 0, isFront = false, mirrorFront = false, outW = 1920, outH = 1080)
            val (cu, cv) = MediaTransform.mapNormalizedPointToBufferUv(0.5f, 0.5f, res.cropMatrix, st)
            assertEquals(0.5f, cu, 1e-4f)
            assertEquals(0.5f, cv, 1e-4f)

            val (lu, lv) = MediaTransform.mapNormalizedPointToBufferUv(-0.2f, 1.5f, res.cropMatrix, st)
            assertTrue(lu in 0f..1f && lv in 0f..1f)
        }
    }

    @Test
    fun isH264KeyframeDetectsAnnexBKeyframesAndRejectsPFrames() {
        val spsPpsIdr = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0, 0, 0, 1, 0x65, 0x88.toByte())
        val rawIdr = byteArrayOf(0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22, 0x10)
        val audThenP = byteArrayOf(0, 0, 0, 1, 0x09, 0x10, 0, 0, 0, 1, 0x41, 0x9A.toByte())

        assertTrue(Protocol.isH264Keyframe(spsPpsIdr))
        assertTrue(Protocol.isH264Keyframe(rawIdr))
        assertFalse(Protocol.isH264Keyframe(pFrame))
        assertFalse(Protocol.isH264Keyframe(audThenP))
    }
}
