package com.pixelfold.holo3d.render

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Interleaved triangle mesh buffer for textured / PBR-lite 3D primitives:
 * [x, y, z, nx, ny, nz, u, v] (8 floats = 32 bytes per vertex)
 */
class TexturedPrimitive(
    vertices: FloatArray,
    val vertexCount: Int,
    val baseColor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f),
    val metallic: Float = 0.1f,
    val roughness: Float = 0.5f,
    val textureBitmap: Bitmap? = null
) {
    val floatBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(vertices.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(vertices)
            position(0)
        }

    var glTextureId: Int = 0

    companion object {
        const val FLOATS_PER_VERTEX = 8
        const val STRIDE_BYTES = FLOATS_PER_VERTEX * 4
    }
}

class TexturedModel(
    val primitives: List<TexturedPrimitive>
) {
    fun resetGlTextures() {
        for (p in primitives) {
            p.glTextureId = 0
        }
    }
}
