package com.pixelfold.holo3d.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GlbLoaderTest {

    @Test
    fun `parses minimal glb binary and normalizes bounding box`() {
        // 3 vertices (pos 3f + norm 3f + uv 2f = 8 floats * 4 = 32 bytes each -> 96 bytes)
        // Triangle spans y from 2.0 to 4.0 (height = 2.0), centered off-origin
        val binBuf = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN)
        val verts = floatArrayOf(
            1f, 2f, 3f, 0f, 0f, 1f, 0f, 1f,
            3f, 2f, 3f, 0f, 0f, 1f, 1f, 1f,
            2f, 4f, 3f, 0f, 0f, 1f, 0.5f, 0f
        )
        for (v in verts) binBuf.putFloat(v)
        val binBytes = binBuf.array()

        val jsonStr = """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0]}],
              "nodes": [{"mesh": 0}],
              "meshes": [{
                "primitives": [{
                  "attributes": {"POSITION": 0, "NORMAL": 1, "TEXCOORD_0": 2},
                  "material": 0
                }]
              }],
              "materials": [{
                "pbrMetallicRoughness": {
                  "baseColorFactor": [0.9, 0.1, 0.1, 1.0],
                  "metallicFactor": 0.3,
                  "roughnessFactor": 0.25
                }
              }],
              "buffers": [{"byteLength": 96}],
              "bufferViews": [
                {"buffer": 0, "byteOffset": 0, "byteLength": 96, "byteStride": 32}
              ],
              "accessors": [
                {"bufferView": 0, "byteOffset": 0, "componentType": 5126, "count": 3, "type": "VEC3"},
                {"bufferView": 0, "byteOffset": 12, "componentType": 5126, "count": 3, "type": "VEC3"},
                {"bufferView": 0, "byteOffset": 24, "componentType": 5126, "count": 3, "type": "VEC2"}
              ]
            }
        """.trimIndent()

        var jsonBytes = jsonStr.toByteArray(Charsets.UTF_8)
        val pad = (4 - (jsonBytes.size % 4)) % 4
        if (pad > 0) {
            jsonBytes = jsonBytes + ByteArray(pad) { 0x20.toByte() }
        }

        val totalLen = 12 + 8 + jsonBytes.size + 8 + binBytes.size
        val glb = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        glb.putInt(0x46546C67) // glTF
        glb.putInt(2)
        glb.putInt(totalLen)

        glb.putInt(jsonBytes.size)
        glb.putInt(0x4E4F534A) // JSON
        glb.put(jsonBytes)

        glb.putInt(binBytes.size)
        glb.putInt(0x004E4942) // BIN
        glb.put(binBytes)

        val glbBytes = glb.array()
        assertTrue(GlbLoader.isGlbBytes(glbBytes))

        val model = GlbLoader.parseGlbBytes(glbBytes, targetHeightM = 0.085f, bitmapDecoder = { null })
        assertNotNull(model)
        assertEquals(1, model!!.primitives.size)

        val prim = model.primitives[0]
        assertEquals(3, prim.vertexCount)
        assertEquals(0.9f, prim.baseColor[0], 1e-4f)
        assertEquals(0.3f, prim.metallic, 1e-4f)

        val fb = prim.floatBuffer
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until prim.vertexCount) {
            val y = fb.get(i * TexturedPrimitive.FLOATS_PER_VERTEX + 1)
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        assertEquals(0f, minY, 1e-4f)
        assertEquals(0.085f, maxY, 1e-4f)
    }
}
