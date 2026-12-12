package com.pixelfold.holo3d.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class RulerBuilderTest {

    private data class Bounds(
        val minX: Float,
        val maxX: Float,
        val minY: Float,
        val maxY: Float,
        val minZ: Float,
        val maxZ: Float
    )

    private fun inspectBuffer(name: String, buf: FloatArray): Bounds {
        assertTrue("$name should be non-empty", buf.isNotEmpty())
        assertEquals("$name stride must be 8 floats", 0, buf.size % 8)
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var i = 0
        while (i < buf.size) {
            val x = buf[i]
            val y = buf[i + 1]
            val z = buf[i + 2]
            val nx = buf[i + 3]
            val ny = buf[i + 4]
            val nz = buf[i + 5]
            val u = buf[i + 6]
            val v = buf[i + 7]

            assertTrue("$name vertex not finite", x.isFinite() && y.isFinite() && z.isFinite())
            assertTrue("$name uv not finite", u.isFinite() && v.isFinite())
            val nLen = sqrt(nx * nx + ny * ny + nz * nz)
            assertEquals("$name normal should be unit length", 1f, nLen, 1e-3f)

            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            if (z < minZ) minZ = z
            if (z > maxZ) maxZ = z
            i += 8
        }
        return Bounds(minX, maxX, minY, maxY, minZ, maxZ)
    }

    @Test
    fun `ruler geometry matches exact 1 to 1 physical meter dimensions`() {
        val meshes = RulerBuilder.buildRulerMeshes()

        val xBounds = inspectBuffer("xRulerFace", meshes.xRulerFace)
        assertEquals(-0.040f, xBounds.minX, 1e-5f)
        assertEquals(0.040f, xBounds.maxX, 1e-5f)
        assertTrue(xBounds.minY > 0f && xBounds.maxY < 0.003f)

        val zBounds = inspectBuffer("zRulerFace", meshes.zRulerFace)
        assertEquals(-0.035f, zBounds.minZ, 1e-5f)
        assertEquals(0.035f, zBounds.maxZ, 1e-5f)

        val yBounds = inspectBuffer("yTowerFaces", meshes.yTowerFaces)
        assertEquals(0.070f, yBounds.maxY, 1e-5f)
        assertTrue(yBounds.minY > 0f && yBounds.minY < 0.003f)

        val metalBounds = inspectBuffer("metalFrame", meshes.metalFrame)
        assertEquals(0f, metalBounds.minY, 1e-5f)
        assertEquals(-0.040f, metalBounds.minX, 1e-5f)
        assertEquals(0.040f, metalBounds.maxX, 1e-5f)

        val lightBounds = inspectBuffer("portalLightBands", meshes.portalLightBands)
        val darkBounds = inspectBuffer("portalDarkBands", meshes.portalDarkBands)
        val portalMinX = minOf(lightBounds.minX, darkBounds.minX)
        val portalMaxX = maxOf(lightBounds.maxX, darkBounds.maxX)
        val portalMaxY = maxOf(lightBounds.maxY, darkBounds.maxY)
        assertTrue(abs(portalMinX - (-0.0312f)) < 1e-4f)
        assertTrue(abs(portalMaxX - 0.0312f) < 1e-4f)
        assertTrue(abs(portalMaxY - 0.0611f) < 2e-3f)

        val redBounds = inspectBuffer("frontSightRed", meshes.frontSightRed)
        val cyanBounds = inspectBuffer("rearTargetCyan", meshes.rearTargetCyan)
        val cyanCenterZ = (cyanBounds.minZ + cyanBounds.maxZ) * 0.5f
        val cyanCenterY = (cyanBounds.minY + cyanBounds.maxY) * 0.5f
        val cyanCenterX = (cyanBounds.minX + cyanBounds.maxX) * 0.5f
        assertEquals(-0.020f, cyanCenterZ, 1e-4f)
        assertEquals(0.035f, cyanCenterY, 1e-4f)
        assertEquals(RulerBuilder.SIGHT_X_M, cyanCenterX, 1e-4f)
        // Front red includes +2.0 cm sight crosshair and +2.5 cm cantilever tip bead
        assertTrue(redBounds.minZ >= 0.018f && redBounds.maxZ <= 0.028f)

        val amberBounds = inspectBuffer("cantileverAmber", meshes.cantileverAmber)
        assertEquals(-0.025f, amberBounds.minZ, 1e-4f)
        assertEquals(0.025f, amberBounds.maxZ, 1e-4f)
        assertEquals(0.060f, (amberBounds.minY + amberBounds.maxY) * 0.5f, 1e-4f)
    }
}
