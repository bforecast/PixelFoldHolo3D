package com.pixelfold.holo3d.render

import android.graphics.Bitmap
import com.pixelfold.holo3d.math.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sin
import kotlin.math.sqrt

data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    fun normalized(): Quat {
        val len = sqrt(x * x + y * y + z * z + w * w)
        return if (len > 1e-6f) Quat(x / len, y / len, z / len, w / len) else IDENTITY
    }

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        fun slerp(a: Quat, b: Quat, t: Float): Quat {
            val qa = a.normalized()
            var qb = b.normalized()
            var dot = qa.x * qb.x + qa.y * qb.y + qa.z * qb.z + qa.w * qb.w
            if (dot < 0f) {
                qb = Quat(-qb.x, -qb.y, -qb.z, -qb.w)
                dot = -dot
            }
            if (dot > 0.9995f) {
                return Quat(
                    qa.x + (qb.x - qa.x) * t,
                    qa.y + (qb.y - qa.y) * t,
                    qa.z + (qb.z - qa.z) * t,
                    qa.w + (qb.w - qa.w) * t
                ).normalized()
            }
            val theta0 = acos(dot.coerceIn(-1f, 1f))
            val sinTheta0 = sin(theta0)
            if (sinTheta0 < 1e-6f) return qa
            val theta = theta0 * t
            val sinTheta = sin(theta)
            val s0 = kotlin.math.cos(theta) - dot * sinTheta / sinTheta0
            val s1 = sinTheta / sinTheta0
            return Quat(
                qa.x * s0 + qb.x * s1,
                qa.y * s0 + qb.y * s1,
                qa.z * s0 + qb.z * s1,
                qa.w * s0 + qb.w * s1
            ).normalized()
        }
    }
}

enum class AnimPath { TRANSLATION, ROTATION, SCALE }

enum class AnimInterp { LINEAR, STEP, CUBICSPLINE }

class GltfAnimChannel(
    val targetNode: Int,
    val path: AnimPath,
    val interpolation: AnimInterp,
    val times: FloatArray,
    val values: FloatArray
)

class GltfAnimationClip(
    val name: String,
    val durationSec: Float,
    val channels: List<GltfAnimChannel>
)

class GltfNode(
    val index: Int,
    val name: String,
    val children: IntArray,
    val baseTranslation: Vec3,
    val baseRotation: Quat,
    val baseScale: Vec3,
    val staticMatrix: FloatArray?,
    val meshIndex: Int,
    val skinIndex: Int
)

class GltfSkin(
    val joints: IntArray,
    val inverseBindMatrices: Array<FloatArray>
)

class SkinnedPrimitive(
    val positions: FloatArray,
    val normals: FloatArray,
    val uvs: FloatArray,
    val joints: ShortArray?,
    val weights: FloatArray?,
    val vertexCount: Int,
    val baseColor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f),
    val metallic: Float = 0.1f,
    val roughness: Float = 0.5f,
    val alphaCutoff: Float = -1f,
    val textureBitmap: Bitmap? = null
) {
    val isSkinned: Boolean get() = joints != null && weights != null

    val staticOrGpuBuffer: FloatBuffer by lazy {
        if (isSkinned) {
            val jArr = joints!!
            val wArr = weights!!
            val out = FloatArray(vertexCount * FLOATS_PER_SKINNED_VERTEX)
            for (v in 0 until vertexCount) {
                val pOff = v * 3
                val uvOff = v * 2
                val jOff = v * 4
                val dOff = v * FLOATS_PER_SKINNED_VERTEX
                out[dOff] = positions[pOff]
                out[dOff + 1] = positions[pOff + 1]
                out[dOff + 2] = positions[pOff + 2]
                out[dOff + 3] = normals[pOff]
                out[dOff + 4] = normals[pOff + 1]
                out[dOff + 5] = normals[pOff + 2]
                out[dOff + 6] = uvs[uvOff]
                out[dOff + 7] = uvs[uvOff + 1]
                out[dOff + 8] = (jArr[jOff].toInt() and 0xFFFF).toFloat()
                out[dOff + 9] = (jArr[jOff + 1].toInt() and 0xFFFF).toFloat()
                out[dOff + 10] = (jArr[jOff + 2].toInt() and 0xFFFF).toFloat()
                out[dOff + 11] = (jArr[jOff + 3].toInt() and 0xFFFF).toFloat()
                out[dOff + 12] = wArr[jOff]
                out[dOff + 13] = wArr[jOff + 1]
                out[dOff + 14] = wArr[jOff + 2]
                out[dOff + 15] = wArr[jOff + 3]
            }
            allocateDirectFloatBuffer(out)
        } else {
            val out = FloatArray(vertexCount * FLOATS_PER_STATIC_VERTEX)
            for (v in 0 until vertexCount) {
                val pOff = v * 3
                val uvOff = v * 2
                val dOff = v * FLOATS_PER_STATIC_VERTEX
                out[dOff] = positions[pOff]
                out[dOff + 1] = positions[pOff + 1]
                out[dOff + 2] = positions[pOff + 2]
                out[dOff + 3] = normals[pOff]
                out[dOff + 4] = normals[pOff + 1]
                out[dOff + 5] = normals[pOff + 2]
                out[dOff + 6] = uvs[uvOff]
                out[dOff + 7] = uvs[uvOff + 1]
            }
            allocateDirectFloatBuffer(out)
        }
    }

    private var cpuScratchFloats: FloatArray? = null
    private var cpuBuffer: FloatBuffer? = null

    fun ensureCpuBuffer(): FloatBuffer {
        val existing = cpuBuffer
        if (existing != null) return existing
        val buf = ByteBuffer
            .allocateDirect(vertexCount * FLOATS_PER_STATIC_VERTEX * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        cpuBuffer = buf
        cpuScratchFloats = FloatArray(vertexCount * FLOATS_PER_STATIC_VERTEX)
        return buf
    }

    fun ensureCpuScratchArray(): FloatArray {
        ensureCpuBuffer()
        return cpuScratchFloats!!
    }

    var glTextureId: Int = 0

    companion object {
        const val FLOATS_PER_STATIC_VERTEX = 8
        const val STRIDE_STATIC_BYTES = FLOATS_PER_STATIC_VERTEX * 4
        const val FLOATS_PER_SKINNED_VERTEX = 16
        const val STRIDE_SKINNED_BYTES = FLOATS_PER_SKINNED_VERTEX * 4

        private fun allocateDirectFloatBuffer(data: FloatArray): FloatBuffer {
            return ByteBuffer
                .allocateDirect(data.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(data)
                    position(0)
                }
        }
    }
}

data class GroundContact(
    val liftY: Float,
    val footCenterX: Float,
    val footCenterZ: Float
)

class GltfMesh(val primitives: List<SkinnedPrimitive>)

class AnimatedGltfModel(
    val nodes: List<GltfNode>,
    val rootNodes: IntArray,
    val meshes: List<GltfMesh>,
    val skins: List<GltfSkin>,
    val animations: List<GltfAnimationClip>,
    val normalizationMatrix: FloatArray,
    val normalizedMin: Vec3 = Vec3(-0.03f, 0f, -0.03f),
    val normalizedMax: Vec3 = Vec3(0.03f, 0.085f, 0.03f),
    val radialBucketMaxR: FloatArray = floatArrayOf(0.026f),
    val radialBucketMinY: FloatArray = floatArrayOf(0f),
    val groundEnvelopePoints: FloatArray = FloatArray(0)
) {
    val hasAnimations: Boolean get() = animations.isNotEmpty()

    /**
     * Computes the exact yaw-invariant minimum vertical lift needed so no real vertex dips
     * below y = 0 when the model is pitched by [pitchRad] (absolute radians) at uniform [scale].
     */
    fun computeTiltFloorLift(pitchRad: Float, scale: Float): Float {
        if (pitchRad <= 1e-4f || radialBucketMaxR.isEmpty()) return 0f
        val cosP = kotlin.math.cos(pitchRad)
        val sinP = kotlin.math.sin(pitchRad)
        var worstY = Float.POSITIVE_INFINITY
        val n = minOf(radialBucketMaxR.size, radialBucketMinY.size)
        for (i in 0 until n) {
            val minY = radialBucketMinY[i]
            if (!minY.isFinite()) continue
            val yTilted = minY * cosP - radialBucketMaxR[i] * sinP
            if (yTilted < worstY) worstY = yTilted
        }
        return if (worstY.isFinite() && worstY < 0f) (-worstY * scale) else 0f
    }

    /**
     * Computes the exact yaw- and pitch-sign-aware vertical lift so the lowest real point of
     * the model touches y = 0.0000 cleanly without floating or clipping into the floor, along
     * with the XZ center of grounded foot contact points for accurate shadow anchoring.
     */
    fun computeExactGroundContact(pitchDeg: Float, yawDeg: Float, scale: Float): GroundContact {
        if (groundEnvelopePoints.size < 3) {
            val lift = computeTiltFloorLift(
                Math.toRadians(kotlin.math.abs(pitchDeg).toDouble()).toFloat(),
                scale
            )
            return GroundContact(lift, 0f, 0f)
        }

        val pitchRad = Math.toRadians(pitchDeg.toDouble()).toFloat()
        val yawRad = Math.toRadians(yawDeg.toDouble()).toFloat()
        val cosP = kotlin.math.cos(pitchRad)
        val sinP = kotlin.math.sin(pitchRad)
        val cosY = kotlin.math.cos(yawRad)
        val sinY = kotlin.math.sin(yawRad)

        var minY2 = Float.POSITIVE_INFINITY
        var i = 0
        while (i + 2 < groundEnvelopePoints.size) {
            val nx = groundEnvelopePoints[i]
            val ny = groundEnvelopePoints[i + 1]
            val nz = groundEnvelopePoints[i + 2]
            val z1 = -nx * sinY + nz * cosY
            val y2 = (ny * cosP - z1 * sinP) * scale
            if (y2 < minY2) minY2 = y2
            i += 3
        }
        if (!minY2.isFinite()) return GroundContact(0f, 0f, 0f)

        val liftY = -minY2
        val touchThresholdY = minY2 + 0.004f
        var sumX = 0f
        var sumZ = 0f
        var count = 0
        i = 0
        while (i + 2 < groundEnvelopePoints.size) {
            val nx = groundEnvelopePoints[i]
            val ny = groundEnvelopePoints[i + 1]
            val nz = groundEnvelopePoints[i + 2]
            val x1 = nx * cosY + nz * sinY
            val z1 = -nx * sinY + nz * cosY
            val y2 = (ny * cosP - z1 * sinP) * scale
            if (y2 <= touchThresholdY) {
                val x2 = x1 * scale
                val z2 = (ny * sinP + z1 * cosP) * scale
                sumX += x2
                sumZ += z2
                count++
            }
            i += 3
        }

        val footX = if (count > 0) (sumX / count).coerceIn(-0.025f, 0.025f) else 0f
        val footZ = if (count > 0) (sumZ / count).coerceIn(-0.025f, 0.025f) else 0f
        return GroundContact(liftY, footX, footZ)
    }

    fun resetGlTextures() {
        for (mesh in meshes) {
            for (p in mesh.primitives) {
                p.glTextureId = 0
            }
        }
    }

    fun collectTextureIds(): IntArray {
        val ids = HashSet<Int>()
        for (mesh in meshes) {
            for (p in mesh.primitives) {
                if (p.glTextureId != 0) ids.add(p.glTextureId)
            }
        }
        return ids.toIntArray()
    }

    fun recycleBitmaps() {
        val seen = HashSet<Bitmap>()
        for (mesh in meshes) {
            for (p in mesh.primitives) {
                val bmp = p.textureBitmap ?: continue
                if (seen.add(bmp) && !bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }
    }
}

sealed class GltfLoadResult {
    data class Success(val model: AnimatedGltfModel) : GltfLoadResult()
    data class Error(val message: String) : GltfLoadResult()
}

object GltfMath {
    fun identityMat4(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    fun setIdentity(out: FloatArray) {
        out[0] = 1f; out[1] = 0f; out[2] = 0f; out[3] = 0f
        out[4] = 0f; out[5] = 1f; out[6] = 0f; out[7] = 0f
        out[8] = 0f; out[9] = 0f; out[10] = 1f; out[11] = 0f
        out[12] = 0f; out[13] = 0f; out[14] = 0f; out[15] = 1f
    }

    fun composeTrs(t: Vec3, r: Quat, s: Vec3, out: FloatArray) {
        val q = r.normalized()
        val x = q.x; val y = q.y; val z = q.z; val w = q.w
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z

        out[0] = (1f - 2f * (yy + zz)) * s.x
        out[1] = (2f * (xy + wz)) * s.x
        out[2] = (2f * (xz - wy)) * s.x
        out[3] = 0f

        out[4] = (2f * (xy - wz)) * s.y
        out[5] = (1f - 2f * (xx + zz)) * s.y
        out[6] = (2f * (yz + wx)) * s.y
        out[7] = 0f

        out[8] = (2f * (xz + wy)) * s.z
        out[9] = (2f * (yz - wx)) * s.z
        out[10] = (1f - 2f * (xx + yy)) * s.z
        out[11] = 0f

        out[12] = t.x
        out[13] = t.y
        out[14] = t.z
        out[15] = 1f
    }

    fun transformPos(m: FloatArray, x: Float, y: Float, z: Float): Vec3 = Vec3(
        m[0] * x + m[4] * y + m[8] * z + m[12],
        m[1] * x + m[5] * y + m[9] * z + m[13],
        m[2] * x + m[6] * y + m[10] * z + m[14]
    )

    fun transformDir(m: FloatArray, x: Float, y: Float, z: Float): Vec3 {
        val rx = m[0] * x + m[4] * y + m[8] * z
        val ry = m[1] * x + m[5] * y + m[9] * z
        val rz = m[2] * x + m[6] * y + m[10] * z
        val len = sqrt(rx * rx + ry * ry + rz * rz)
        return if (len > 1e-6f) Vec3(rx / len, ry / len, rz / len) else Vec3(0f, 1f, 0f)
    }

    /**
     * Extract translation, rotation quaternion, and scale from a column-major glTF matrix.
     */
    fun decomposeMatrix(m: FloatArray): Triple<Vec3, Quat, Vec3> {
        val tx = m[12]; val ty = m[13]; val tz = m[14]
        val sx = sqrt(m[0] * m[0] + m[1] * m[1] + m[2] * m[2]).coerceAtLeast(1e-6f)
        val sy = sqrt(m[4] * m[4] + m[5] * m[5] + m[6] * m[6]).coerceAtLeast(1e-6f)
        val sz = sqrt(m[8] * m[8] + m[9] * m[9] + m[10] * m[10]).coerceAtLeast(1e-6f)

        val r00 = m[0] / sx; val r10 = m[1] / sx; val r20 = m[2] / sx
        val r01 = m[4] / sy; val r11 = m[5] / sy; val r21 = m[6] / sy
        val r02 = m[8] / sz; val r12 = m[9] / sz; val r22 = m[10] / sz

        val trace = r00 + r11 + r22
        val q = if (trace > 0f) {
            val s = sqrt(trace + 1f) * 2f
            Quat((r21 - r12) / s, (r02 - r20) / s, (r10 - r01) / s, 0.25f * s)
        } else if (r00 > r11 && r00 > r22) {
            val s = sqrt(1f + r00 - r11 - r22) * 2f
            Quat(0.25f * s, (r01 + r10) / s, (r02 + r20) / s, (r21 - r12) / s)
        } else if (r11 > r22) {
            val s = sqrt(1f + r11 - r00 - r22) * 2f
            Quat((r01 + r10) / s, 0.25f * s, (r12 + r21) / s, (r02 - r20) / s)
        } else {
            val s = sqrt(1f + r22 - r00 - r11) * 2f
            Quat((r02 + r20) / s, (r12 + r21) / s, 0.25f * s, (r10 - r01) / s)
        }.normalized()

        val detSign = if (
            r00 * (r11 * r22 - r12 * r21) -
            r01 * (r10 * r22 - r12 * r20) +
            r02 * (r10 * r21 - r11 * r20) < 0f
        ) -1f else 1f
        return Triple(Vec3(tx, ty, tz), q, Vec3(sx * detSign, sy, sz))
    }
}
