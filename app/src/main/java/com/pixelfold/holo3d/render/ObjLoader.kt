package com.pixelfold.holo3d.render

import android.content.Context
import android.net.Uri
import com.pixelfold.holo3d.math.Vec3
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.max

/**
 * Lightweight Wavefront .OBJ parser that normalizes arbitrary models
 * to fit neatly on the Pixel Fold stage (bottom resting at y = 0).
 */
object ObjLoader {

    fun loadFromUri(context: Context, uri: Uri, targetHeightM: Float = 0.085f): MeshData? {
        val positions = ArrayList<Vec3>()
        val normals = ArrayList<Vec3>()
        val outFloats = ArrayList<Float>()

        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        context.contentResolver.openInputStream(uri)?.use { stream ->
            BufferedReader(InputStreamReader(stream)).use { reader ->
                reader.forEachLine { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                    val parts = line.split(Regex("\\s+"))
                    when (parts[0]) {
                        "v" -> if (parts.size >= 4) {
                            val x = parts[1].toFloatOrNull() ?: 0f
                            val y = parts[2].toFloatOrNull() ?: 0f
                            val z = parts[3].toFloatOrNull() ?: 0f
                            positions.add(Vec3(x, y, z))
                            if (x < minX) minX = x
                            if (x > maxX) maxX = x
                            if (y < minY) minY = y
                            if (y > maxY) maxY = y
                            if (z < minZ) minZ = z
                            if (z > maxZ) maxZ = z
                        }

                        "vn" -> if (parts.size >= 4) {
                            val nx = parts[1].toFloatOrNull() ?: 0f
                            val ny = parts[2].toFloatOrNull() ?: 1f
                            val nz = parts[3].toFloatOrNull() ?: 0f
                            normals.add(Vec3(nx, ny, nz).normalized())
                        }

                        "f" -> if (parts.size >= 4 && positions.isNotEmpty()) {
                            val faceVerts = ArrayList<Pair<Int, Int>>(parts.size - 1)
                            for (i in 1 until parts.size) {
                                val tokens = parts[i].split("/")
                                val vIdxRaw = tokens[0].toIntOrNull() ?: continue
                                val vIdx = if (vIdxRaw > 0) vIdxRaw - 1 else positions.size + vIdxRaw
                                val nIdxRaw = tokens.getOrNull(2)?.toIntOrNull()
                                val nIdx = when {
                                    nIdxRaw == null -> -1
                                    nIdxRaw > 0 -> nIdxRaw - 1
                                    else -> normals.size + nIdxRaw
                                }
                                if (vIdx in positions.indices) {
                                    faceVerts.add(vIdx to nIdx)
                                }
                            }
                            // Fan triangulation for triangles/quads/n-gons
                            for (i in 1 until faceVerts.size - 1) {
                                val (i0, n0) = faceVerts[0]
                                val (i1, n1) = faceVerts[i]
                                val (i2, n2) = faceVerts[i + 1]
                                val p0 = positions[i0]
                                val p1 = positions[i1]
                                val p2 = positions[i2]
                                val faceNormal = (p1 - p0).cross(p2 - p0).normalized()

                                val na = if (n0 in normals.indices) normals[n0] else faceNormal
                                val nb = if (n1 in normals.indices) normals[n1] else faceNormal
                                val nc = if (n2 in normals.indices) normals[n2] else faceNormal

                                appendVertex(outFloats, p0, na)
                                appendVertex(outFloats, p1, nb)
                                appendVertex(outFloats, p2, nc)
                            }
                        }
                    }
                }
            }
        } ?: return null

        if (outFloats.isEmpty()) return null

        // Normalize model so center X/Z = 0, bottom Y = 0, max dimension = targetHeightM
        val centerX = (minX + maxX) * 0.5f
        val centerZ = (minZ + maxZ) * 0.5f
        val span = max(max(maxX - minX, maxY - minY), maxZ - minZ).coerceAtLeast(1e-5f)
        val scale = targetHeightM / span

        for (i in 0 until outFloats.size step MeshData.FLOATS_PER_VERTEX) {
            outFloats[i] = (outFloats[i] - centerX) * scale
            outFloats[i + 1] = (outFloats[i + 1] - minY) * scale
            outFloats[i + 2] = (outFloats[i + 2] - centerZ) * scale
        }

        val arr = outFloats.toFloatArray()
        return MeshData(arr, arr.size / MeshData.FLOATS_PER_VERTEX)
    }

    private fun appendVertex(out: MutableList<Float>, p: Vec3, n: Vec3) {
        out.add(p.x)
        out.add(p.y)
        out.add(p.z)
        out.add(n.x)
        out.add(n.y)
        out.add(n.z)
        // Holographic cyan-blue tint
        out.add(0.28f)
        out.add(0.68f)
        out.add(1.0f)
    }
}
