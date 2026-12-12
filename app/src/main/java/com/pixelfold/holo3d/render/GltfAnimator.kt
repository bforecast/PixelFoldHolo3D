package com.pixelfold.holo3d.render

import com.pixelfold.holo3d.math.OffAxisMath
import com.pixelfold.holo3d.math.Vec3
import java.nio.FloatBuffer
import kotlin.math.min

/**
 * Zero-allocation-per-frame glTF 2.0 keyframe & skeletal skinning evaluator.
 * Pure Kotlin (no android.opengl.Matrix dependency) so JVM unit tests run directly.
 */
class GltfAnimator(val model: AnimatedGltfModel) {

    companion object {
        const val MAX_GPU_JOINTS = 128
    }

    @Volatile var isPlaying: Boolean = model.hasAnimations
    @Volatile var activeClipIndex: Int = 0
    @Volatile var currentTimeSec: Float = 0f
    @Volatile var playbackSpeed: Float = 1.0f

    private val nodeCount = model.nodes.size
    private val nodeTranslations = Array(nodeCount) { model.nodes[it].baseTranslation }
    private val nodeRotations = Array(nodeCount) { model.nodes[it].baseRotation }
    private val nodeScales = Array(nodeCount) { model.nodes[it].baseScale }
    private val nodeAnimated = BooleanArray(nodeCount)
    private val localMatrices = Array(nodeCount) { FloatArray(16) }
    val worldMatrices: Array<FloatArray> = Array(nodeCount) { GltfMath.identityMat4() }

    val jointPalette = FloatArray(MAX_GPU_JOINTS * 16)
    private val tmpJointMat = FloatArray(16)
    private val identityMat = GltfMath.identityMat4()

    init {
        evaluateAt(0f)
    }

    fun advance(dtSec: Float) {
        if (!isPlaying || model.animations.isEmpty()) return
        val clip = model.animations.getOrNull(activeClipIndex) ?: return
        currentTimeSec += dtSec * playbackSpeed
        if (clip.durationSec > 1e-5f) {
            currentTimeSec %= clip.durationSec
            if (currentTimeSec < 0f) currentTimeSec += clip.durationSec
        } else {
            currentTimeSec = 0f
        }
        evaluateAt(currentTimeSec)
    }

    fun setClip(index: Int): String? {
        if (model.animations.isEmpty()) return null
        val safeIdx = ((index % model.animations.size) + model.animations.size) % model.animations.size
        activeClipIndex = safeIdx
        currentTimeSec = 0f
        evaluateAt(0f)
        return model.animations[safeIdx].name.ifBlank { "Clip ${safeIdx + 1}" }
    }

    fun currentClipDisplayLabel(): String {
        if (model.animations.isEmpty()) return "Static"
        val clip = model.animations.getOrNull(activeClipIndex) ?: return "Static"
        val base = clip.name.ifBlank { "Anim" }
        return if (model.animations.size > 1) {
            "$base ${activeClipIndex + 1}/${model.animations.size}"
        } else {
            base
        }
    }

    fun evaluateAt(timeSec: Float) {
        for (i in 0 until nodeCount) {
            val n = model.nodes[i]
            nodeTranslations[i] = n.baseTranslation
            nodeRotations[i] = n.baseRotation
            nodeScales[i] = n.baseScale
            nodeAnimated[i] = false
        }

        val clip = model.animations.getOrNull(activeClipIndex)
        if (clip != null) {
            val t = if (clip.durationSec > 1e-5f && (timeSec < 0f || timeSec > clip.durationSec)) {
                val m = timeSec % clip.durationSec
                if (m < 0f) m + clip.durationSec else m
            } else {
                timeSec
            }
            for (ch in clip.channels) {
                val nodeIdx = ch.targetNode
                if (nodeIdx !in 0 until nodeCount) continue
                sampleChannel(ch, t)
                nodeAnimated[nodeIdx] = true
            }
        }

        for (rootIdx in model.rootNodes) {
            if (rootIdx in 0 until nodeCount) {
                updateHierarchy(rootIdx, identityMat)
            }
        }
    }

    private fun updateHierarchy(nodeIdx: Int, parentWorld: FloatArray) {
        val node = model.nodes[nodeIdx]
        val local = localMatrices[nodeIdx]
        val staticMat = node.staticMatrix
        if (staticMat != null && !nodeAnimated[nodeIdx]) {
            System.arraycopy(staticMat, 0, local, 0, 16)
        } else {
            GltfMath.composeTrs(
                nodeTranslations[nodeIdx],
                nodeRotations[nodeIdx],
                nodeScales[nodeIdx],
                local
            )
        }
        OffAxisMath.multiplyMat4(worldMatrices[nodeIdx], parentWorld, local)
        val world = worldMatrices[nodeIdx]
        for (childIdx in node.children) {
            if (childIdx in 0 until nodeCount) {
                updateHierarchy(childIdx, world)
            }
        }
    }

    private fun sampleChannel(ch: GltfAnimChannel, t: Float) {
        val times = ch.times
        val values = ch.values
        if (times.isEmpty()) return
        val comps = if (ch.path == AnimPath.ROTATION) 4 else 3
        val nodeIdx = ch.targetNode

        if (times.size == 1 || t <= times[0]) {
            writeSample(nodeIdx, ch.path, values, if (ch.interpolation == AnimInterp.CUBICSPLINE) comps else 0)
            return
        }
        val lastIdx = times.size - 1
        if (t >= times[lastIdx]) {
            val off = if (ch.interpolation == AnimInterp.CUBICSPLINE) lastIdx * comps * 3 + comps else lastIdx * comps
            writeSample(nodeIdx, ch.path, values, off)
            return
        }

        // Binary search for bracket [i0, i0 + 1]
        var lo = 0
        var hi = lastIdx
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] <= t) lo = mid else hi = mid
        }
        val i0 = lo
        val i1 = lo + 1
        val t0 = times[i0]
        val t1 = times[i1]
        val dt = (t1 - t0).coerceAtLeast(1e-6f)
        val s = ((t - t0) / dt).coerceIn(0f, 1f)

        when (ch.interpolation) {
            AnimInterp.STEP -> {
                writeSample(nodeIdx, ch.path, values, i0 * comps)
            }

            AnimInterp.LINEAR -> {
                val o0 = i0 * comps
                val o1 = i1 * comps
                when (ch.path) {
                    AnimPath.TRANSLATION -> nodeTranslations[nodeIdx] = Vec3(
                        values[o0] + (values[o1] - values[o0]) * s,
                        values[o0 + 1] + (values[o1 + 1] - values[o0 + 1]) * s,
                        values[o0 + 2] + (values[o1 + 2] - values[o0 + 2]) * s
                    )
                    AnimPath.SCALE -> nodeScales[nodeIdx] = Vec3(
                        values[o0] + (values[o1] - values[o0]) * s,
                        values[o0 + 1] + (values[o1 + 1] - values[o0 + 1]) * s,
                        values[o0 + 2] + (values[o1 + 2] - values[o0 + 2]) * s
                    )
                    AnimPath.ROTATION -> {
                        val qa = Quat(values[o0], values[o0 + 1], values[o0 + 2], values[o0 + 3])
                        val qb = Quat(values[o1], values[o1 + 1], values[o1 + 2], values[o1 + 3])
                        nodeRotations[nodeIdx] = Quat.slerp(qa, qb, s)
                    }
                }
            }

            AnimInterp.CUBICSPLINE -> {
                val stride = comps * 3
                val v0Off = i0 * stride + comps
                val b0Off = i0 * stride + 2 * comps
                val a1Off = i1 * stride
                val v1Off = i1 * stride + comps

                val s2 = s * s
                val s3 = s2 * s
                val h00 = 2f * s3 - 3f * s2 + 1f
                val h10 = s3 - 2f * s2 + s
                val h01 = -2f * s3 + 3f * s2
                val h11 = s3 - s2

                fun hermite(c: Int): Float =
                    h00 * values[v0Off + c] +
                        h10 * dt * values[b0Off + c] +
                        h01 * values[v1Off + c] +
                        h11 * dt * values[a1Off + c]

                when (ch.path) {
                    AnimPath.TRANSLATION -> nodeTranslations[nodeIdx] = Vec3(hermite(0), hermite(1), hermite(2))
                    AnimPath.SCALE -> nodeScales[nodeIdx] = Vec3(hermite(0), hermite(1), hermite(2))
                    AnimPath.ROTATION -> nodeRotations[nodeIdx] =
                        Quat(hermite(0), hermite(1), hermite(2), hermite(3)).normalized()
                }
            }
        }
    }

    private fun writeSample(nodeIdx: Int, path: AnimPath, values: FloatArray, off: Int) {
        if (off < 0 || off + (if (path == AnimPath.ROTATION) 3 else 2) >= values.size) return
        when (path) {
            AnimPath.TRANSLATION -> nodeTranslations[nodeIdx] = Vec3(values[off], values[off + 1], values[off + 2])
            AnimPath.SCALE -> nodeScales[nodeIdx] = Vec3(values[off], values[off + 1], values[off + 2])
            AnimPath.ROTATION -> nodeRotations[nodeIdx] =
                Quat(values[off], values[off + 1], values[off + 2], values[off + 3]).normalized()
        }
    }

    fun fillGpuJointMatrices(skinIndex: Int, outFlat: FloatArray = jointPalette): Int {
        val skin = model.skins.getOrNull(skinIndex) ?: return 0
        val count = min(skin.joints.size, MAX_GPU_JOINTS)
        for (j in 0 until count) {
            val jointNodeIdx = skin.joints[j]
            if (jointNodeIdx in 0 until nodeCount) {
                OffAxisMath.multiplyMat4(tmpJointMat, worldMatrices[jointNodeIdx], skin.inverseBindMatrices[j])
                System.arraycopy(tmpJointMat, 0, outFlat, j * 16, 16)
            } else {
                System.arraycopy(identityMat, 0, outFlat, j * 16, 16)
            }
        }
        return count
    }

    /**
     * CPU linear-blend skinning fallback for skins exceeding MAX_GPU_JOINTS (or unit tests).
     */
    fun evaluateCpuSkinnedBuffer(prim: SkinnedPrimitive, skinIndex: Int): FloatBuffer {
        val buf = prim.ensureCpuBuffer()
        val out = prim.ensureCpuScratchArray()
        val skin = model.skins.getOrNull(skinIndex)
        val jArr = prim.joints
        val wArr = prim.weights
        if (skin == null || jArr == null || wArr == null) {
            for (v in 0 until prim.vertexCount) {
                val pOff = v * 3; val uvOff = v * 2; val dOff = v * 8
                out[dOff] = prim.positions[pOff]
                out[dOff + 1] = prim.positions[pOff + 1]
                out[dOff + 2] = prim.positions[pOff + 2]
                out[dOff + 3] = prim.normals[pOff]
                out[dOff + 4] = prim.normals[pOff + 1]
                out[dOff + 5] = prim.normals[pOff + 2]
                out[dOff + 6] = prim.uvs[uvOff]
                out[dOff + 7] = prim.uvs[uvOff + 1]
            }
            buf.clear()
            buf.put(out)
            buf.position(0)
            return buf
        }

        val allJoints = Array(skin.joints.size) { j ->
            val m = FloatArray(16)
            val nodeIdx = skin.joints[j]
            if (nodeIdx in 0 until nodeCount) {
                OffAxisMath.multiplyMat4(m, worldMatrices[nodeIdx], skin.inverseBindMatrices[j])
            } else {
                GltfMath.setIdentity(m)
            }
            m
        }

        val blended = FloatArray(16)
        for (v in 0 until prim.vertexCount) {
            blended.fill(0f)
            val jBase = v * 4
            for (k in 0 until 4) {
                val w = wArr[jBase + k]
                if (w <= 0f) continue
                val ji = jArr[jBase + k].toInt() and 0xFFFF
                val jm = if (ji in allJoints.indices) allJoints[ji] else identityMat
                for (c in 0 until 16) {
                    blended[c] += jm[c] * w
                }
            }
            val pOff = v * 3
            val uvOff = v * 2
            val dOff = v * 8
            val tp = GltfMath.transformPos(blended, prim.positions[pOff], prim.positions[pOff + 1], prim.positions[pOff + 2])
            val tn = GltfMath.transformDir(blended, prim.normals[pOff], prim.normals[pOff + 1], prim.normals[pOff + 2])
            out[dOff] = tp.x
            out[dOff + 1] = tp.y
            out[dOff + 2] = tp.z
            out[dOff + 3] = tn.x
            out[dOff + 4] = tn.y
            out[dOff + 5] = tn.z
            out[dOff + 6] = prim.uvs[uvOff]
            out[dOff + 7] = prim.uvs[uvOff + 1]
        }

        buf.clear()
        buf.put(out)
        buf.position(0)
        return buf
    }
}
