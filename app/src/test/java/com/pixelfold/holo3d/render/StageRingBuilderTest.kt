package com.pixelfold.holo3d.render

import com.pixelfold.holo3d.math.OffAxisMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StageRingBuilderTest {

    @Test
    fun `normalizeSignedYawDeg wraps arbitrary angles into minus 180 to plus 180`() {
        assertEquals(0f, StageRingBuilder.normalizeSignedYawDeg(0f), 1e-4f)
        assertEquals(18f, StageRingBuilder.normalizeSignedYawDeg(18f), 1e-4f)
        assertEquals(90f, StageRingBuilder.normalizeSignedYawDeg(90f), 1e-4f)
        assertEquals(-90f, StageRingBuilder.normalizeSignedYawDeg(-90f), 1e-4f)
        assertEquals(180f, StageRingBuilder.normalizeSignedYawDeg(180f), 1e-4f)
        assertEquals(180f, StageRingBuilder.normalizeSignedYawDeg(-180f), 1e-4f)
        assertEquals(-170f, StageRingBuilder.normalizeSignedYawDeg(190f), 1e-4f)
        assertEquals(170f, StageRingBuilder.normalizeSignedYawDeg(-190f), 1e-4f)
        assertEquals(0f, StageRingBuilder.normalizeSignedYawDeg(360f), 1e-4f)
        assertEquals(180f, StageRingBuilder.normalizeSignedYawDeg(540f), 1e-4f)
    }

    @Test
    fun `stage ring dial quad stays strictly within lower half screen bounds on Pixel Fold`() {
        val widthM = 0.1233f
        val lowerHeightM = 0.0738f
        val zAnchor = OffAxisMath.computeTabletopStageAnchorZ(lowerHeightM, 120f)
        val ringR = OffAxisMath.computeStageRingRadius(widthM, lowerHeightM)
        val maxWorldExtent = StageRingBuilder.RING_QUAD_HALF_EXTENT * ringR

        assertTrue("Dial top must clear hinge crease (z > 0)", zAnchor - maxWorldExtent > 0.001f)
        assertTrue("Dial bottom must clear front bezel", zAnchor + maxWorldExtent < lowerHeightM - 0.001f)
        assertTrue("Dial sides must clear horizontal bezels", maxWorldExtent < widthM * 0.5f - 0.005f)

        val verts = StageRingBuilder.buildDialQuadVertices()
        assertEquals(6 * TexturedPrimitive.FLOATS_PER_VERTEX, verts.size)
        for (i in 0 until 6) {
            val u = verts[i * 8 + 6]
            val v = verts[i * 8 + 7]
            assertTrue("u out of range: $u", u == 0f || u == 1f)
            assertTrue("v out of range: $v", v == 0f || v == 1f)
        }
    }
}
