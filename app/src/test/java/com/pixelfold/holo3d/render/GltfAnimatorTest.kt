package com.pixelfold.holo3d.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.math.sqrt

class GltfAnimatorTest {

    private fun packGlb(jsonStr: String, binBytes: ByteArray): ByteArray {
        var jsonBytes = jsonStr.toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - (jsonBytes.size % 4)) % 4
        if (jsonPad > 0) jsonBytes += ByteArray(jsonPad) { 0x20.toByte() }

        val binPad = (4 - (binBytes.size % 4)) % 4
        val paddedBin = if (binPad > 0) binBytes + ByteArray(binPad) else binBytes

        val totalLen = 12 + 8 + jsonBytes.size + 8 + paddedBin.size
        val glb = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        glb.putInt(0x46546C67)
        glb.putInt(2)
        glb.putInt(totalLen)
        glb.putInt(jsonBytes.size)
        glb.putInt(0x4E4F534A)
        glb.put(jsonBytes)
        glb.putInt(paddedBin.size)
        glb.putInt(0x004E4942)
        glb.put(paddedBin)
        return glb.array()
    }

    @Test
    fun `node translation and quaternion slerp animation interpolates accurately and loops`() {
        val bin = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        // offset 0: 3 vertex positions (36 bytes)
        bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(1f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(0f); bin.putFloat(1f); bin.putFloat(0f)
        // offset 36: times [0.0, 1.0] (8 bytes)
        bin.putFloat(0f); bin.putFloat(1.0f)
        // offset 44: translations (0,0,0) -> (2,4,0) (24 bytes)
        bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(2f); bin.putFloat(4f); bin.putFloat(0f)
        // offset 68: rotations identity -> 90 deg around Y (32 bytes)
        val s45 = sqrt(0.5f)
        bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(1f)
        bin.putFloat(0f); bin.putFloat(s45); bin.putFloat(0f); bin.putFloat(s45)

        val json = """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0]}],
              "nodes": [{"mesh": 0}],
              "meshes": [{"primitives": [{"attributes": {"POSITION": 0}}]}],
              "animations": [{
                "name": "SlideAndTurn",
                "samplers": [
                  {"input": 1, "output": 2, "interpolation": "LINEAR"},
                  {"input": 1, "output": 3, "interpolation": "LINEAR"}
                ],
                "channels": [
                  {"sampler": 0, "target": {"node": 0, "path": "translation"}},
                  {"sampler": 1, "target": {"node": 0, "path": "rotation"}}
                ]
              }],
              "buffers": [{"byteLength": 100}],
              "bufferViews": [
                {"buffer": 0, "byteOffset": 0, "byteLength": 36},
                {"buffer": 0, "byteOffset": 36, "byteLength": 8},
                {"buffer": 0, "byteOffset": 44, "byteLength": 24},
                {"buffer": 0, "byteOffset": 68, "byteLength": 32}
              ],
              "accessors": [
                {"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3"},
                {"bufferView": 1, "componentType": 5126, "count": 2, "type": "SCALAR"},
                {"bufferView": 2, "componentType": 5126, "count": 2, "type": "VEC3"},
                {"bufferView": 3, "componentType": 5126, "count": 2, "type": "VEC4"}
              ]
            }
        """.trimIndent()

        val res = GlbLoader.loadAnimatedFromGlbBytes(packGlb(json, bin.array().copyOf(100)), bitmapDecoder = { null })
        assertTrue(res is GltfLoadResult.Success)
        val model = (res as GltfLoadResult.Success).model
        assertTrue(model.hasAnimations)
        assertEquals("SlideAndTurn", model.animations[0].name)

        val animator = GltfAnimator(model)
        animator.evaluateAt(0.5f)
        val pHalf = GltfMath.transformPos(animator.worldMatrices[0], 1f, 0f, 0f)
        // Midpoint translation is (1, 2, 0), rotation is 45 deg around Y: (1,0,0) -> (cos45, 0, -sin45)
        assertEquals(1f + s45, pHalf.x, 1e-4f)
        assertEquals(2f, pHalf.y, 1e-4f)
        assertEquals(-s45, pHalf.z, 1e-4f)

        // Advancing by 1.5s from t=0 wraps modulo duration (1.0s) to t=0.5s
        animator.evaluateAt(0f)
        animator.advance(1.5f)
        val pLoop = GltfMath.transformPos(animator.worldMatrices[0], 1f, 0f, 0f)
        assertEquals(1f + s45, pLoop.x, 1e-4f)
        assertEquals(2f, pLoop.y, 1e-4f)
        assertEquals(-s45, pLoop.z, 1e-4f)
    }

    @Test
    fun `two-bone skeletal skinning rotates vertex by 90 degrees within 1e-4 accuracy`() {
        val id = GltfMath.identityMat4()
        val s45 = sqrt(0.5f)
        val cleanBin = ByteBuffer.allocate(264).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFloat(0f); putFloat(0f); putFloat(0f)
            putFloat(0.2f); putFloat(0f); putFloat(0f)
            putFloat(0f); putFloat(2f); putFloat(0f)
            put(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0))
            for (i in 0 until 3) { putFloat(1f); putFloat(0f); putFloat(0f); putFloat(0f) }
            for (m in 0 until 2) for (f in id) putFloat(f)
            putFloat(0f); putFloat(1f)
            putFloat(0f); putFloat(0f); putFloat(0f); putFloat(1f)
            putFloat(0f); putFloat(0f); putFloat(s45); putFloat(s45)
        }.array()

        val json = """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0, 1]}],
              "nodes": [
                {"mesh": 0, "skin": 0},
                {"children": [2]},
                {"name": "tip_bone"}
              ],
              "skins": [{"joints": [1, 2], "inverseBindMatrices": 3}],
              "meshes": [{"primitives": [{"attributes": {"POSITION": 0, "JOINTS_0": 1, "WEIGHTS_0": 2}}]}],
              "animations": [{
                "name": "Wave",
                "samplers": [{"input": 4, "output": 5, "interpolation": "LINEAR"}],
                "channels": [{"sampler": 0, "target": {"node": 2, "path": "rotation"}}]
              }],
              "buffers": [{"byteLength": 264}],
              "bufferViews": [
                {"buffer": 0, "byteOffset": 0, "byteLength": 36},
                {"buffer": 0, "byteOffset": 36, "byteLength": 12},
                {"buffer": 0, "byteOffset": 48, "byteLength": 48},
                {"buffer": 0, "byteOffset": 96, "byteLength": 128},
                {"buffer": 0, "byteOffset": 224, "byteLength": 8},
                {"buffer": 0, "byteOffset": 232, "byteLength": 32}
              ],
              "accessors": [
                {"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3"},
                {"bufferView": 1, "componentType": 5121, "count": 3, "type": "VEC4"},
                {"bufferView": 2, "componentType": 5126, "count": 3, "type": "VEC4"},
                {"bufferView": 3, "componentType": 5126, "count": 2, "type": "MAT4"},
                {"bufferView": 4, "componentType": 5126, "count": 2, "type": "SCALAR"},
                {"bufferView": 5, "componentType": 5126, "count": 2, "type": "VEC4"}
              ]
            }
        """.trimIndent()

        val res = GlbLoader.loadAnimatedFromGlbBytes(packGlb(json, cleanBin), bitmapDecoder = { null })
        assertTrue(res is GltfLoadResult.Success)
        val model = (res as GltfLoadResult.Success).model
        val prim = model.meshes[0].primitives[0]
        assertTrue(prim.isSkinned)

        val animator = GltfAnimator(model)
        animator.evaluateAt(1.0f)
        val cpuBuf = animator.evaluateCpuSkinnedBuffer(prim, 0)
        // Vertex 2 (index 2 * 8) was at (0, 2, 0); +90° around Z maps (0, 2, 0) -> (-2, 0, 0)
        assertEquals(-2f, cpuBuf.get(2 * 8 + 0), 1e-4f)
        assertEquals(0f, cpuBuf.get(2 * 8 + 1), 1e-4f)
        assertEquals(0f, cpuBuf.get(2 * 8 + 2), 1e-4f)
    }

    @Test
    fun `step and cubicspline interpolation modes evaluate per gltf spec`() {
        // STEP: [0 -> 10] from 0..1 -> at t=0.8 still value 0
        // CUBICSPLINE: 2 keyframes (in, val, out) * 2 = 6 vec3s (72 bytes):
        // k0: in=(0,0,0), val=(0,0,0), out=(0,0,0); k1: in=(0,0,0), val=(1,0,0), out=(0,0,0)
        // At s=0.5 with zero tangents: h01 = -2*(0.125) + 3*(0.25) = 0.5 -> (0.5, 0, 0)
        val bin = ByteBuffer.allocate(200).order(ByteOrder.LITTLE_ENDIAN)
        // off 0 (36B): mesh
        bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(1f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(0f); bin.putFloat(1f); bin.putFloat(0f)
        // off 36 (8B): times [0, 1]
        bin.putFloat(0f); bin.putFloat(1f)
        // off 44 (24B): STEP translations (0,0,0) -> (10,0,0)
        bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(10f); bin.putFloat(0f); bin.putFloat(0f)
        // off 68 (72B): CUBICSPLINE translations
        for (i in 0 until 4) { bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f) } // in0, v0, out0, in1
        bin.putFloat(1f); bin.putFloat(0f); bin.putFloat(0f) // v1
        bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f) // out1

        val json = """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0, 1]}],
              "nodes": [{"mesh": 0}, {"name": "cubic"}],
              "meshes": [{"primitives": [{"attributes": {"POSITION": 0}}]}],
              "animations": [{
                "name": "Modes",
                "samplers": [
                  {"input": 1, "output": 2, "interpolation": "STEP"},
                  {"input": 1, "output": 3, "interpolation": "CUBICSPLINE"}
                ],
                "channels": [
                  {"sampler": 0, "target": {"node": 0, "path": "translation"}},
                  {"sampler": 1, "target": {"node": 1, "path": "translation"}}
                ]
              }],
              "buffers": [{"byteLength": 140}],
              "bufferViews": [
                {"buffer": 0, "byteOffset": 0, "byteLength": 36},
                {"buffer": 0, "byteOffset": 36, "byteLength": 8},
                {"buffer": 0, "byteOffset": 44, "byteLength": 24},
                {"buffer": 0, "byteOffset": 68, "byteLength": 72}
              ],
              "accessors": [
                {"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3"},
                {"bufferView": 1, "componentType": 5126, "count": 2, "type": "SCALAR"},
                {"bufferView": 2, "componentType": 5126, "count": 2, "type": "VEC3"},
                {"bufferView": 3, "componentType": 5126, "count": 6, "type": "VEC3"}
              ]
            }
        """.trimIndent()

        val res = GlbLoader.loadAnimatedFromGlbBytes(packGlb(json, bin.array().copyOf(140)), bitmapDecoder = { null })
        assertTrue(res is GltfLoadResult.Success)
        val animator = GltfAnimator((res as GltfLoadResult.Success).model)

        animator.evaluateAt(0.5f)
        assertEquals(0f, animator.worldMatrices[0][12], 1e-4f)
        assertEquals(0.5f, animator.worldMatrices[1][12], 1e-4f)

        animator.evaluateAt(1.0f)
        assertEquals(10f, animator.worldMatrices[0][12], 1e-4f)
        assertEquals(1.0f, animator.worldMatrices[1][12], 1e-4f)
    }

    @Test
    fun `directory gltf loader reads external bin file and builds animated model`() {
        val dir = createTempDirectory("gltf_dir_test").toFile()
        try {
            val binBytes = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).apply {
                putFloat(0f); putFloat(0f); putFloat(0f)
                putFloat(1f); putFloat(0f); putFloat(0f)
                putFloat(0f); putFloat(2f); putFloat(0f)
            }.array()
            File(dir, "scene.bin").writeBytes(binBytes)
            File(dir, "scene.gltf").writeText(
                """
                {
                  "asset": {"version": "2.0"},
                  "scene": 0,
                  "scenes": [{"nodes": [0]}],
                  "nodes": [{"mesh": 0}],
                  "meshes": [{"primitives": [{"attributes": {"POSITION": 0}}]}],
                  "buffers": [{"uri": "scene.bin", "byteLength": 36}],
                  "bufferViews": [{"buffer": 0, "byteOffset": 0, "byteLength": 36}],
                  "accessors": [{"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3"}]
                }
                """.trimIndent()
            )
            val res = GlbLoader.loadAnimatedFromDirectory(dir, targetHeightM = 0.085f, bitmapDecoder = { null })
            assertTrue(res is GltfLoadResult.Success)
            val model = (res as GltfLoadResult.Success).model
            assertEquals(3, model.meshes[0].primitives[0].vertexCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `normalization encompasses full animation cycle so dipping geometry stays above floor`() {
        val bin = ByteBuffer.allocate(160).order(ByteOrder.LITTLE_ENDIAN)
        // off 0 (36B): triangle at (0,0,0), (1,0,0), (0,1,0)
        bin.putFloat(0f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(1f); bin.putFloat(0f); bin.putFloat(0f)
        bin.putFloat(0f); bin.putFloat(1f); bin.putFloat(0f)
        // off 36 (12B): times [0.0, 0.5, 1.0]
        bin.putFloat(0f); bin.putFloat(0.5f); bin.putFloat(1.0f)
        // off 48 (36B): translation y: 1.0 -> -2.0 -> 1.0
        bin.putFloat(0f); bin.putFloat(1f); bin.putFloat(0f)
        bin.putFloat(0f); bin.putFloat(-2f); bin.putFloat(0f)
        bin.putFloat(0f); bin.putFloat(1f); bin.putFloat(0f)

        val json = """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0]}],
              "nodes": [{"mesh": 0}],
              "meshes": [{"primitives": [{"attributes": {"POSITION": 0}}]}],
              "animations": [{
                "name": "Dip",
                "samplers": [{"input": 1, "output": 2, "interpolation": "LINEAR"}],
                "channels": [{"sampler": 0, "target": {"node": 0, "path": "translation"}}]
              }],
              "buffers": [{"byteLength": 84}],
              "bufferViews": [
                {"buffer": 0, "byteOffset": 0, "byteLength": 36},
                {"buffer": 0, "byteOffset": 36, "byteLength": 12},
                {"buffer": 0, "byteOffset": 48, "byteLength": 36}
              ],
              "accessors": [
                {"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3"},
                {"bufferView": 1, "componentType": 5126, "count": 3, "type": "SCALAR"},
                {"bufferView": 2, "componentType": 5126, "count": 3, "type": "VEC3"}
              ]
            }
        """.trimIndent()

        val res = GlbLoader.loadAnimatedFromGlbBytes(
            packGlb(json, bin.array().copyOf(84)),
            targetHeightM = 0.085f,
            bitmapDecoder = { null }
        )
        assertTrue(res is GltfLoadResult.Success)
        val model = (res as GltfLoadResult.Success).model
        val animator = GltfAnimator(model)
        val combined = FloatArray(16)

        animator.evaluateAt(0.5f)
        com.pixelfold.holo3d.math.OffAxisMath.multiplyMat4(combined, model.normalizationMatrix, animator.worldMatrices[0])
        val pDip = GltfMath.transformPos(combined, 0f, 0f, 0f)
        assertTrue("Dipping vertex at t=0.5s must stay >= floor y=0, got ${pDip.y}", pDip.y >= -1e-4f)

        animator.evaluateAt(0.0f)
        com.pixelfold.holo3d.math.OffAxisMath.multiplyMat4(combined, model.normalizationMatrix, animator.worldMatrices[0])
        val pPeak = GltfMath.transformPos(combined, 0f, 1f, 0f)
        assertEquals(0.085f, pPeak.y, 1e-3f)
    }

    @Test
    fun `radial envelope tilt lift avoids over-lifting high wide wings`() {
        // T-shaped triangle: narrow base at (0,0,0), wide wings high in the air at (-2, 1.5, 0) and (+2, 1.5, 0)
        // Span = 4.0 -> targetHeightM = 0.085 -> wing radius = 0.0425 m, wing height = 0.031875 m
        val bin = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFloat(0f); putFloat(0f); putFloat(0f)
            putFloat(-2f); putFloat(1.5f); putFloat(0f)
            putFloat(2f); putFloat(1.5f); putFloat(0f)
        }.array()
        val json = """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0]}],
              "nodes": [{"mesh": 0}],
              "meshes": [{"primitives": [{"attributes": {"POSITION": 0}}]}],
              "buffers": [{"byteLength": 36}],
              "bufferViews": [{"buffer": 0, "byteOffset": 0, "byteLength": 36}],
              "accessors": [{"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3"}]
            }
        """.trimIndent()

        val res = GlbLoader.loadAnimatedFromGlbBytes(packGlb(json, bin), targetHeightM = 0.085f, bitmapDecoder = { null })
        assertTrue(res is GltfLoadResult.Success)
        val model = (res as GltfLoadResult.Success).model
        val lift = model.computeTiltFloorLift(Math.toRadians(35.0).toFloat(), 1.0f)
        // Base is at (0,0,0) -> 0 lift; wings at y=0.0319, r=0.0425 -> 0.0319*cos35 - 0.0425*sin35 = +0.0017 > 0!
        assertTrue("Expected radial envelope lift < 0.005m, got $lift", lift < 0.005f)
    }

    @Test
    fun `exact ground contact keeps feet flush at y=0 across yaw angles when pitched`() {
        // Wide-legged asymmetric bot: wide feet along +-X (x=+-2.0, z=+-0.5, y=0) plus head at (0, 3, 0)
        val rawPts = floatArrayOf(
            -2.0f, 0f, -0.5f,
            2.0f, 0f, -0.5f,
            0f, 3.0f, 0f,
            -2.0f, 0f, 0.5f,
            2.0f, 0f, 0.5f,
            0f, 3.0f, 0f
        )
        val bin = ByteBuffer.allocate(rawPts.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (v in rawPts) putFloat(v)
        }.array()
        val json = """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0]}],
              "nodes": [{"mesh": 0}],
              "meshes": [{"primitives": [{"attributes": {"POSITION": 0}}]}],
              "buffers": [{"byteLength": ${bin.size}}],
              "bufferViews": [{"buffer": 0, "byteOffset": 0, "byteLength": ${bin.size}}],
              "accessors": [{"bufferView": 0, "componentType": 5126, "count": 6, "type": "VEC3"}]
            }
        """.trimIndent()

        val res = GlbLoader.loadAnimatedFromGlbBytes(packGlb(json, bin), targetHeightM = 0.085f, bitmapDecoder = { null })
        assertTrue(res is GltfLoadResult.Success)
        val model = (res as GltfLoadResult.Success).model

        fun minTransformedY(liftY: Float, pitchDeg: Float, yawDeg: Float): Float {
            val pitchRad = Math.toRadians(pitchDeg.toDouble()).toFloat()
            val yawRad = Math.toRadians(yawDeg.toDouble()).toFloat()
            val cosP = kotlin.math.cos(pitchRad)
            val sinP = kotlin.math.sin(pitchRad)
            val cosY = kotlin.math.cos(yawRad)
            val sinY = kotlin.math.sin(yawRad)
            var minY = Float.POSITIVE_INFINITY
            var i = 0
            while (i + 2 < rawPts.size) {
                val p = GltfMath.transformPos(model.normalizationMatrix, rawPts[i], rawPts[i + 1], rawPts[i + 2])
                val z1 = -p.x * sinY + p.z * cosY
                val y2 = (p.y * cosP - z1 * sinP) + liftY
                if (y2 < minY) minY = y2
                i += 3
            }
            return minY
        }

        val cYaw0 = model.computeExactGroundContact(pitchDeg = -30f, yawDeg = 0f, scale = 1.0f)
        val oldLift = model.computeTiltFloorLift(Math.toRadians(30.0).toFloat(), 1.0f)
        assertTrue("Exact yaw=0 lift ($cYaw0) should be >2x tighter than old radial lift ($oldLift)", cYaw0.liftY < oldLift * 0.5f)
        assertEquals(0f, minTransformedY(cYaw0.liftY, -30f, 0f), 2e-4f)

        val cYaw90 = model.computeExactGroundContact(pitchDeg = -30f, yawDeg = 90f, scale = 1.0f)
        assertTrue("Rotated 90 deg must lift wide legs higher ($cYaw90 vs $cYaw0)", cYaw90.liftY > cYaw0.liftY * 2f)
        assertEquals(0f, minTransformedY(cYaw90.liftY, -30f, 90f), 2e-4f)

        val cFlat = model.computeExactGroundContact(pitchDeg = 0f, yawDeg = 35f, scale = 1.0f)
        assertEquals(0f, cFlat.liftY, 1e-5f)
    }

    @Test
    fun `robust floor baseline locks onto flat standing plateau despite single outlier dip`() {
        val frameMinYs = floatArrayOf(
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0.10f, -0.04f
        )
        val groundY = GlbLoader.selectRobustFloorY(frameMinYs, globalMinY = -0.04f, globalMaxY = 1.96f)
        assertEquals(0f, groundY, 1e-5f)
    }

    @Test
    fun `robust floor baseline keeps global minimum for continuously oscillating flying animation`() {
        val frameMinYs = FloatArray(17) { i ->
            0.4f * kotlin.math.cos(Math.PI * 2.0 * i / 16.0).toFloat()
        }
        val globalMin = frameMinYs.minOrNull()!!
        val groundY = GlbLoader.selectRobustFloorY(frameMinYs, globalMinY = globalMin, globalMaxY = 2.0f)
        assertEquals(globalMin, groundY, 1e-5f)
    }

    @Test
    fun `draco compressed gltf returns descriptive error instead of throwing`() {
        val gltf = """
            {
              "asset": {"version": "2.0"},
              "extensionsRequired": ["KHR_draco_mesh_compression"],
              "meshes": []
            }
        """.trimIndent()
        val res = GlbLoader.loadAnimatedFromGlbBytes(packGlb(gltf, ByteArray(0)), bitmapDecoder = { null })
        assertTrue(res is GltfLoadResult.Error)
        assertTrue((res as GltfLoadResult.Error).message.contains("Draco"))
    }
}
