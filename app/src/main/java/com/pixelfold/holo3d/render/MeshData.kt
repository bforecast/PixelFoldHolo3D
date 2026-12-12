package com.pixelfold.holo3d.render

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Interleaved triangle mesh buffer:
 * [x, y, z, nx, ny, nz, r, g, b] (9 floats = 36 bytes per vertex)
 */
class MeshData(
    vertices: FloatArray,
    val vertexCount: Int,
    val isPointCloud: Boolean = false
) {
    val floatBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(vertices.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(vertices)
            position(0)
        }

    companion object {
        const val FLOATS_PER_VERTEX = 9
        const val STRIDE_BYTES = FLOATS_PER_VERTEX * 4
    }
}
