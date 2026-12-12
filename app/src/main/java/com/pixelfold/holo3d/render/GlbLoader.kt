package com.pixelfold.holo3d.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.pixelfold.holo3d.math.OffAxisMath
import com.pixelfold.holo3d.math.Vec3
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.ZipInputStream
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Self-contained glTF 2.0 binary (.glb), directory (.gltf + .bin + textures), and .zip archive
 * parser supporting multi-primitive meshes, node hierarchies, skeletal skinning, keyframe animations,
 * PBR materials, alpha mask cutoff, and embedded/external textures.
 */
object GlbLoader {

    private const val GLB_MAGIC = 0x46546C67 // "glTF"
    private const val CHUNK_JSON = 0x4E4F534A
    private const val CHUNK_BIN = 0x004E4942
    private const val ZIP_MAGIC = 0x04034B50 // PK\x03\x04

    private const val CT_BYTE = 5120
    private const val CT_UBYTE = 5121
    private const val CT_SHORT = 5122
    private const val CT_USHORT = 5123
    private const val CT_UINT = 5125
    private const val CT_FLOAT = 5126

    fun isGlbBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val bb = ByteBuffer.wrap(bytes, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        return bb.int == GLB_MAGIC
    }

    fun isZipBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val bb = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN)
        return bb.int == ZIP_MAGIC
    }

    fun loadFromUri(
        context: Context,
        uri: Uri,
        targetHeightM: Float = 0.085f
    ): TexturedModel? {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        return parseGlbBytes(bytes, targetHeightM)
    }

    fun parseGlbBytes(
        bytes: ByteArray,
        targetHeightM: Float = 0.085f,
        bitmapDecoder: (ByteArray) -> Bitmap? = ::decodeScaledBitmap
    ): TexturedModel? {
        val res = loadAnimatedFromGlbBytes(bytes, targetHeightM, bitmapDecoder) as? GltfLoadResult.Success
            ?: return null
        val anim = res.model
        val animator = GltfAnimator(anim)
        val outPrims = ArrayList<TexturedPrimitive>()
        val combinedMat = FloatArray(16)
        for (node in anim.nodes) {
            if (node.meshIndex !in anim.meshes.indices) continue
            val mesh = anim.meshes[node.meshIndex]
            OffAxisMath.multiplyMat4(combinedMat, anim.normalizationMatrix, animator.worldMatrices[node.index])
            for (prim in mesh.primitives) {
                val verts = FloatArray(prim.vertexCount * TexturedPrimitive.FLOATS_PER_VERTEX)
                for (v in 0 until prim.vertexCount) {
                    val pOff = v * 3; val uvOff = v * 2; val dOff = v * TexturedPrimitive.FLOATS_PER_VERTEX
                    val wp = GltfMath.transformPos(combinedMat, prim.positions[pOff], prim.positions[pOff + 1], prim.positions[pOff + 2])
                    val wn = GltfMath.transformDir(combinedMat, prim.normals[pOff], prim.normals[pOff + 1], prim.normals[pOff + 2])
                    verts[dOff] = wp.x; verts[dOff + 1] = wp.y; verts[dOff + 2] = wp.z
                    verts[dOff + 3] = wn.x; verts[dOff + 4] = wn.y; verts[dOff + 5] = wn.z
                    verts[dOff + 6] = prim.uvs[uvOff]; verts[dOff + 7] = prim.uvs[uvOff + 1]
                }
                outPrims.add(
                    TexturedPrimitive(
                        vertices = verts,
                        vertexCount = prim.vertexCount,
                        baseColor = prim.baseColor,
                        metallic = prim.metallic,
                        roughness = prim.roughness,
                        textureBitmap = prim.textureBitmap
                    )
                )
            }
        }
        return if (outPrims.isEmpty()) null else TexturedModel(outPrims)
    }

    fun loadAnimatedFromGlbBytes(
        bytes: ByteArray,
        targetHeightM: Float = 0.085f,
        bitmapDecoder: (ByteArray) -> Bitmap? = ::decodeScaledBitmap
    ): GltfLoadResult {
        if (!isGlbBytes(bytes)) return GltfLoadResult.Error("不是有效的 .glb 二进制文件")
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.int
        val version = buf.int
        val totalLen = buf.int
        if (magic != GLB_MAGIC || version != 2 || totalLen > bytes.size) {
            return GltfLoadResult.Error("不支持的 GLB 版本或文件损坏")
        }

        var jsonStr: String? = null
        var binOffset = 0
        var binLength = 0

        while (buf.remaining() >= 8) {
            val chunkLen = buf.int
            val chunkType = buf.int
            if (chunkLen < 0 || chunkLen > buf.remaining()) break
            val pos = buf.position()
            if (chunkType == CHUNK_JSON) {
                jsonStr = String(bytes, pos, chunkLen, Charsets.UTF_8)
            } else if (chunkType == CHUNK_BIN) {
                binOffset = pos
                binLength = chunkLen
            }
            buf.position(pos + chunkLen)
        }

        val jsonText = jsonStr ?: return GltfLoadResult.Error("GLB 缺少 JSON 场景块")
        val binSlice = if (binLength > 0) {
            ByteBuffer.wrap(bytes, binOffset, binLength).slice().order(ByteOrder.LITTLE_ENDIAN)
        } else {
            ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
        }

        val root = try {
            JSONObject(jsonText)
        } catch (t: Throwable) {
            return GltfLoadResult.Error("glTF JSON 解析失败: ${t.message}")
        }

        return parseGltfJson(
            root = root,
            bufferProvider = { idx, uri ->
                if (uri == null && idx == 0) binSlice else decodeDataUri(uri)?.let {
                    ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                }
            },
            imageBytesProvider = { uri -> decodeDataUri(uri) },
            targetHeightM = targetHeightM,
            bitmapDecoder = bitmapDecoder
        )
    }

    fun loadAnimatedFromDirectory(
        dir: File,
        targetHeightM: Float = 0.085f,
        bitmapDecoder: (ByteArray) -> Bitmap? = ::decodeScaledBitmap
    ): GltfLoadResult {
        if (!dir.exists() || !dir.isDirectory) {
            return GltfLoadResult.Error("模型目录不存在")
        }
        val glbFile = dir.walkTopDown().firstOrNull { it.isFile && it.extension.equals("glb", true) }
        if (glbFile != null) {
            return loadAnimatedFromGlbBytes(glbFile.readBytes(), targetHeightM, bitmapDecoder)
        }

        val sceneGltf = dir.walkTopDown().firstOrNull { it.isFile && it.name.equals("scene.gltf", true) }
            ?: dir.walkTopDown().firstOrNull { it.isFile && it.extension.equals("gltf", true) }
            ?: return GltfLoadResult.Error("压缩包内未找到 .gltf 或 .glb 文件")

        val baseDir = sceneGltf.parentFile ?: dir
        val canonicalBase = baseDir.canonicalPath

        fun readRelativeBytes(uri: String?): ByteArray? {
            if (uri.isNullOrBlank()) return null
            decodeDataUri(uri)?.let { return it }
            val decoded = try {
                URLDecoder.decode(uri, "UTF-8")
            } catch (_: Throwable) {
                uri
            }.replace('\\', '/').trimStart('/')
            val candidate = File(baseDir, decoded)
            val canon = try {
                candidate.canonicalPath
            } catch (_: Throwable) {
                return null
            }
            if (!canon.startsWith(canonicalBase + File.separator) && canon != canonicalBase) {
                return null
            }
            return if (candidate.isFile) candidate.readBytes() else null
        }

        val root = try {
            JSONObject(sceneGltf.readText(Charsets.UTF_8))
        } catch (t: Throwable) {
            return GltfLoadResult.Error("scene.gltf 解析失败: ${t.message}")
        }

        return parseGltfJson(
            root = root,
            bufferProvider = { _, uri ->
                readRelativeBytes(uri)?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
            },
            imageBytesProvider = { uri -> readRelativeBytes(uri) },
            targetHeightM = targetHeightM,
            bitmapDecoder = bitmapDecoder
        )
    }

    fun loadAnimatedFromZipBytes(
        zipBytes: ByteArray,
        targetHeightM: Float = 0.085f,
        bitmapDecoder: (ByteArray) -> Bitmap? = ::decodeScaledBitmap
    ): GltfLoadResult {
        if (!isZipBytes(zipBytes)) return GltfLoadResult.Error("不是有效的 ZIP 压缩包")
        val files = HashMap<String, ByteArray>()
        var totalSize = 0L
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val normName = entry.name.replace('\\', '/').trimStart('/')
                    if (!normName.contains("..")) {
                        val bytes = zis.readBytes()
                        totalSize += bytes.size
                        if (totalSize > 160L * 1024L * 1024L) {
                            return GltfLoadResult.Error("ZIP 解压内容过大（超过 160 MB 限制）")
                        }
                        files[normName] = bytes
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val glbEntry = files.entries.firstOrNull { it.key.endsWith(".glb", ignoreCase = true) }
        if (glbEntry != null) {
            return loadAnimatedFromGlbBytes(glbEntry.value, targetHeightM, bitmapDecoder)
        }

        val gltfKey = files.keys.firstOrNull { it.substringAfterLast('/').equals("scene.gltf", true) }
            ?: files.keys.firstOrNull { it.endsWith(".gltf", ignoreCase = true) }
            ?: return GltfLoadResult.Error("ZIP 中未找到 .gltf 或 .glb 文件")

        val gltfDirPrefix = gltfKey.substringBeforeLast('/', "")
        fun lookupRelative(uri: String?): ByteArray? {
            if (uri.isNullOrBlank()) return null
            decodeDataUri(uri)?.let { return it }
            val decoded = try {
                URLDecoder.decode(uri, "UTF-8")
            } catch (_: Throwable) {
                uri
            }.replace('\\', '/').trimStart('/')
            val combined = if (gltfDirPrefix.isEmpty()) decoded else "$gltfDirPrefix/$decoded"
            return files[combined] ?: files[decoded]
        }

        val gltfBytes = files[gltfKey] ?: return GltfLoadResult.Error("无法读取 gltf 文件")
        val root = try {
            JSONObject(String(gltfBytes, Charsets.UTF_8))
        } catch (t: Throwable) {
            return GltfLoadResult.Error("gltf JSON 解析失败: ${t.message}")
        }

        return parseGltfJson(
            root = root,
            bufferProvider = { _, uri ->
                lookupRelative(uri)?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
            },
            imageBytesProvider = { uri -> lookupRelative(uri) },
            targetHeightM = targetHeightM,
            bitmapDecoder = bitmapDecoder
        )
    }

    private fun parseGltfJson(
        root: JSONObject,
        bufferProvider: (Int, String?) -> ByteBuffer?,
        imageBytesProvider: (String?) -> ByteArray?,
        targetHeightM: Float,
        bitmapDecoder: (ByteArray) -> Bitmap?
    ): GltfLoadResult {
        if (hasDracoExtension(root)) {
            return GltfLoadResult.Error("该模型使用了 Draco 压缩格式，暂不支持，请换选标准 glTF/GLB 模型")
        }

        val buffersJson = root.optJSONArray("buffers") ?: JSONArray()
        val bufferSlices = ArrayList<ByteBuffer>(buffersJson.length())
        for (i in 0 until buffersJson.length()) {
            val bObj = buffersJson.getJSONObject(i)
            val uri = if (bObj.has("uri") && !bObj.isNull("uri")) bObj.optString("uri", "") else null
            val slice = bufferProvider(i, uri?.takeIf { it.isNotEmpty() })
                ?: ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
            bufferSlices.add(slice.order(ByteOrder.LITTLE_ENDIAN))
        }

        val accessors = root.optJSONArray("accessors") ?: JSONArray()
        val bufferViews = root.optJSONArray("bufferViews") ?: JSONArray()
        val meshesJson = root.optJSONArray("meshes") ?: JSONArray()
        val nodesJson = root.optJSONArray("nodes") ?: JSONArray()
        val materialsJson = root.optJSONArray("materials") ?: JSONArray()
        val texturesJson = root.optJSONArray("textures") ?: JSONArray()
        val imagesJson = root.optJSONArray("images") ?: JSONArray()
        val skinsJson = root.optJSONArray("skins") ?: JSONArray()
        val animationsJson = root.optJSONArray("animations") ?: JSONArray()

        val decodedImages = HashMap<Int, Bitmap?>()
        fun getTextureBitmap(texIndex: Int): Bitmap? {
            if (texIndex < 0 || texIndex >= texturesJson.length()) return null
            val imgIndex = texturesJson.getJSONObject(texIndex).optInt("source", -1)
            if (imgIndex < 0 || imgIndex >= imagesJson.length()) return null
            if (decodedImages.containsKey(imgIndex)) return decodedImages[imgIndex]

            val imgObj = imagesJson.getJSONObject(imgIndex)
            val bvIdx = imgObj.optInt("bufferView", -1)
            val imgBytes: ByteArray? = if (bvIdx in 0 until bufferViews.length()) {
                val bv = bufferViews.getJSONObject(bvIdx)
                val slice = bufferSlices.getOrNull(bv.optInt("buffer", 0))
                val off = bv.optInt("byteOffset", 0)
                val len = bv.optInt("byteLength", 0)
                if (slice != null && off >= 0 && off + len <= slice.capacity()) {
                    ByteArray(len).also { arr ->
                        val dup = slice.duplicate()
                        dup.position(off)
                        dup.get(arr)
                    }
                } else {
                    null
                }
            } else {
                val uri = if (imgObj.has("uri") && !imgObj.isNull("uri")) imgObj.optString("uri", "") else null
                imageBytesProvider(uri?.takeIf { it.isNotEmpty() })
            }
            val bmp = imgBytes?.let(bitmapDecoder)
            decodedImages[imgIndex] = bmp
            return bmp
        }

        // Parse meshes (preserve glTF indices)
        val parsedMeshes = ArrayList<GltfMesh>(meshesJson.length())
        for (mIdx in 0 until meshesJson.length()) {
            val meshObj = meshesJson.getJSONObject(mIdx)
            val primsJson = meshObj.optJSONArray("primitives") ?: JSONArray()
            val primList = ArrayList<SkinnedPrimitive>(primsJson.length())

            for (pIdx in 0 until primsJson.length()) {
                val primObj = primsJson.getJSONObject(pIdx)
                val primExt = primObj.optJSONObject("extensions")
                if (primExt != null && primExt.has("KHR_draco_mesh_compression")) {
                    return GltfLoadResult.Error("该模型使用了 Draco 压缩格式，暂不支持，请换选标准 glTF/GLB 模型")
                }

                val mode = primObj.optInt("mode", 4)
                if (mode != 4 && mode != 5) continue // TRIANGLES or TRIANGLE_STRIP

                val attrs = primObj.optJSONObject("attributes") ?: continue
                val posAccIdx = attrs.optInt("POSITION", -1)
                if (posAccIdx < 0) continue

                val positions = readFloatAttr(posAccIdx, 3, accessors, bufferViews, bufferSlices)
                val srcVertCount = positions.size / 3
                if (srcVertCount <= 0) continue

                val normAccIdx = attrs.optInt("NORMAL", -1)
                val normals = if (normAccIdx >= 0) {
                    readFloatAttr(normAccIdx, 3, accessors, bufferViews, bufferSlices)
                } else {
                    FloatArray(0)
                }

                val uvAccIdx = attrs.optInt("TEXCOORD_0", -1)
                val uvs = if (uvAccIdx >= 0) {
                    readFloatAttr(uvAccIdx, 2, accessors, bufferViews, bufferSlices)
                } else {
                    FloatArray(0)
                }

                val jointsAccIdx = attrs.optInt("JOINTS_0", -1)
                val weightsAccIdx = attrs.optInt("WEIGHTS_0", -1)
                val hasSkinAttrs = jointsAccIdx >= 0 && weightsAccIdx >= 0
                val rawJoints = if (hasSkinAttrs) readJointsAttr(jointsAccIdx, accessors, bufferViews, bufferSlices) else null
                val rawWeights = if (hasSkinAttrs) readFloatAttr(weightsAccIdx, 4, accessors, bufferViews, bufferSlices) else null

                val indicesAccIdx = primObj.optInt("indices", -1)
                val rawIndices = if (indicesAccIdx >= 0) {
                    readIndexList(indicesAccIdx, accessors, bufferViews, bufferSlices)
                } else {
                    IntArray(srcVertCount) { it }
                }

                val triIndices = if (mode == 5) convertStripToTriangles(rawIndices) else rawIndices
                val triCount = triIndices.size / 3
                if (triCount <= 0) continue

                val validTriIndices = ArrayList<Int>(triCount * 3)
                for (t in 0 until triCount) {
                    val i0 = triIndices[t * 3]
                    val i1 = triIndices[t * 3 + 1]
                    val i2 = triIndices[t * 3 + 2]
                    if (i0 in 0 until srcVertCount && i1 in 0 until srcVertCount && i2 in 0 until srcVertCount) {
                        validTriIndices.add(i0)
                        validTriIndices.add(i1)
                        validTriIndices.add(i2)
                    }
                }
                val outVertCount = validTriIndices.size
                if (outVertCount == 0) continue

                val outPos = FloatArray(outVertCount * 3)
                val outNorm = FloatArray(outVertCount * 3)
                val outUv = FloatArray(outVertCount * 2)
                val hasSkinValid = rawJoints != null && rawWeights != null &&
                    rawJoints.size >= srcVertCount * 4 && rawWeights.size >= srcVertCount * 4
                val outJoints = if (hasSkinValid) ShortArray(outVertCount * 4) else null
                val outWeights = if (hasSkinValid) FloatArray(outVertCount * 4) else null

                val hasNorm = normals.size >= srcVertCount * 3
                val hasUv = uvs.size >= srcVertCount * 2

                for (t in 0 until outVertCount step 3) {
                    val i0 = validTriIndices[t]
                    val i1 = validTriIndices[t + 1]
                    val i2 = validTriIndices[t + 2]

                    val p0 = Vec3(positions[i0 * 3], positions[i0 * 3 + 1], positions[i0 * 3 + 2])
                    val p1 = Vec3(positions[i1 * 3], positions[i1 * 3 + 1], positions[i1 * 3 + 2])
                    val p2 = Vec3(positions[i2 * 3], positions[i2 * 3 + 1], positions[i2 * 3 + 2])
                    val faceN = if (!hasNorm) (p1 - p0).cross(p2 - p0).normalized() else null

                    val cornerIds = intArrayOf(i0, i1, i2)
                    for (c in 0 until 3) {
                        val src = cornerIds[c]
                        val dst = t + c
                        outPos[dst * 3] = positions[src * 3]
                        outPos[dst * 3 + 1] = positions[src * 3 + 1]
                        outPos[dst * 3 + 2] = positions[src * 3 + 2]

                        if (hasNorm) {
                            outNorm[dst * 3] = normals[src * 3]
                            outNorm[dst * 3 + 1] = normals[src * 3 + 1]
                            outNorm[dst * 3 + 2] = normals[src * 3 + 2]
                        } else {
                            outNorm[dst * 3] = faceN!!.x
                            outNorm[dst * 3 + 1] = faceN.y
                            outNorm[dst * 3 + 2] = faceN.z
                        }

                        if (hasUv) {
                            outUv[dst * 2] = uvs[src * 2]
                            outUv[dst * 2 + 1] = uvs[src * 2 + 1]
                        }

                        if (outJoints != null && outWeights != null) {
                            val jSrc = src * 4
                            val jDst = dst * 4
                            outJoints[jDst] = rawJoints!![jSrc]
                            outJoints[jDst + 1] = rawJoints[jSrc + 1]
                            outJoints[jDst + 2] = rawJoints[jSrc + 2]
                            outJoints[jDst + 3] = rawJoints[jSrc + 3]

                            val w0 = rawWeights!![jSrc].coerceAtLeast(0f)
                            val w1 = rawWeights[jSrc + 1].coerceAtLeast(0f)
                            val w2 = rawWeights[jSrc + 2].coerceAtLeast(0f)
                            val w3 = rawWeights[jSrc + 3].coerceAtLeast(0f)
                            val wSum = w0 + w1 + w2 + w3
                            if (wSum > 1e-5f) {
                                val inv = 1f / wSum
                                outWeights[jDst] = w0 * inv
                                outWeights[jDst + 1] = w1 * inv
                                outWeights[jDst + 2] = w2 * inv
                                outWeights[jDst + 3] = w3 * inv
                            } else {
                                outWeights[jDst] = 1f
                            }
                        }
                    }
                }

                var baseColor = floatArrayOf(1f, 1f, 1f, 1f)
                var metallic = 0.1f
                var roughness = 0.5f
                var alphaCutoff = -1f
                var bmp: Bitmap? = null

                val matIdx = primObj.optInt("material", -1)
                if (matIdx in 0 until materialsJson.length()) {
                    val matObj = materialsJson.getJSONObject(matIdx)
                    if (matObj.optString("alphaMode") == "MASK") {
                        alphaCutoff = matObj.optDouble("alphaCutoff", 0.5).toFloat().coerceIn(0f, 1f)
                    }
                    val pbr = matObj.optJSONObject("pbrMetallicRoughness")
                    if (pbr != null) {
                        val bcf = pbr.optJSONArray("baseColorFactor")
                        if (bcf != null && bcf.length() >= 4) {
                            baseColor = floatArrayOf(
                                bcf.getDouble(0).toFloat(),
                                bcf.getDouble(1).toFloat(),
                                bcf.getDouble(2).toFloat(),
                                bcf.getDouble(3).toFloat()
                            )
                        }
                        metallic = pbr.optDouble("metallicFactor", 1.0).toFloat().coerceIn(0f, 1f)
                        roughness = pbr.optDouble("roughnessFactor", 1.0).toFloat().coerceIn(0.05f, 1f)
                        val bct = pbr.optJSONObject("baseColorTexture")
                        if (bct != null) {
                            bmp = getTextureBitmap(bct.optInt("index", -1))
                        }
                    }
                }

                primList.add(
                    SkinnedPrimitive(
                        positions = outPos,
                        normals = outNorm,
                        uvs = outUv,
                        joints = outJoints,
                        weights = outWeights,
                        vertexCount = outVertCount,
                        baseColor = baseColor,
                        metallic = metallic,
                        roughness = roughness,
                        alphaCutoff = alphaCutoff,
                        textureBitmap = bmp
                    )
                )
            }
            parsedMeshes.add(GltfMesh(primList))
        }

        if (parsedMeshes.none { it.primitives.isNotEmpty() }) {
            return GltfLoadResult.Error("模型中未包含可渲染的三角网格")
        }

        // Parse nodes
        val parsedNodes = ArrayList<GltfNode>(nodesJson.length())
        val isChildNode = BooleanArray(nodesJson.length())
        for (nIdx in 0 until nodesJson.length()) {
            val nodeObj = nodesJson.getJSONObject(nIdx)
            val childrenJson = nodeObj.optJSONArray("children")
            val children = if (childrenJson != null) {
                IntArray(childrenJson.length()) { i ->
                    val c = childrenJson.getInt(i)
                    if (c in isChildNode.indices) isChildNode[c] = true
                    c
                }
            } else {
                IntArray(0)
            }

            val matArr = nodeObj.optJSONArray("matrix")
            var staticMat: FloatArray? = null
            var baseT = Vec3(0f, 0f, 0f)
            var baseR = Quat.IDENTITY
            var baseS = Vec3(1f, 1f, 1f)

            if (matArr != null && matArr.length() == 16) {
                val m = FloatArray(16) { matArr.getDouble(it).toFloat() }
                staticMat = m
                val (dt, dr, ds) = GltfMath.decomposeMatrix(m)
                baseT = dt
                baseR = dr
                baseS = ds
            } else {
                val tArr = nodeObj.optJSONArray("translation")
                if (tArr != null && tArr.length() >= 3) {
                    baseT = Vec3(tArr.getDouble(0).toFloat(), tArr.getDouble(1).toFloat(), tArr.getDouble(2).toFloat())
                }
                val rArr = nodeObj.optJSONArray("rotation")
                if (rArr != null && rArr.length() >= 4) {
                    baseR = Quat(
                        rArr.getDouble(0).toFloat(),
                        rArr.getDouble(1).toFloat(),
                        rArr.getDouble(2).toFloat(),
                        rArr.getDouble(3).toFloat()
                    ).normalized()
                }
                val sArr = nodeObj.optJSONArray("scale")
                if (sArr != null && sArr.length() >= 3) {
                    baseS = Vec3(sArr.getDouble(0).toFloat(), sArr.getDouble(1).toFloat(), sArr.getDouble(2).toFloat())
                }
            }

            parsedNodes.add(
                GltfNode(
                    index = nIdx,
                    name = nodeObj.optString("name", "node_$nIdx"),
                    children = children,
                    baseTranslation = baseT,
                    baseRotation = baseR,
                    baseScale = baseS,
                    staticMatrix = staticMat,
                    meshIndex = nodeObj.optInt("mesh", -1),
                    skinIndex = nodeObj.optInt("skin", -1)
                )
            )
        }

        // Determine scene root nodes
        val scenesJson = root.optJSONArray("scenes")
        val sceneIdx = root.optInt("scene", 0)
        val rootNodes: IntArray = if (scenesJson != null && sceneIdx in 0 until scenesJson.length()) {
            val rn = scenesJson.getJSONObject(sceneIdx).optJSONArray("nodes") ?: JSONArray()
            IntArray(rn.length()) { rn.getInt(it) }
        } else {
            val orphanList = ArrayList<Int>()
            for (i in 0 until parsedNodes.size) {
                if (!isChildNode[i]) orphanList.add(i)
            }
            orphanList.toIntArray()
        }

        // Parse skins
        val parsedSkins = ArrayList<GltfSkin>(skinsJson.length())
        for (sIdx in 0 until skinsJson.length()) {
            val skinObj = skinsJson.getJSONObject(sIdx)
            val jArr = skinObj.optJSONArray("joints") ?: JSONArray()
            val joints = IntArray(jArr.length()) { jArr.getInt(it) }
            val ibmAcc = skinObj.optInt("inverseBindMatrices", -1)
            val rawIbms = if (ibmAcc >= 0) {
                readFloatAttr(ibmAcc, 16, accessors, bufferViews, bufferSlices)
            } else {
                FloatArray(0)
            }
            val ibms = Array(joints.size) { j ->
                val off = j * 16
                if (off + 16 <= rawIbms.size) {
                    FloatArray(16) { k -> rawIbms[off + k] }
                } else {
                    GltfMath.identityMat4()
                }
            }
            parsedSkins.add(GltfSkin(joints, ibms))
        }

        // Parse animations
        val parsedClips = ArrayList<GltfAnimationClip>(animationsJson.length())
        for (aIdx in 0 until animationsJson.length()) {
            val animObj = animationsJson.getJSONObject(aIdx)
            val samplersJson = animObj.optJSONArray("samplers") ?: JSONArray()
            val channelsJson = animObj.optJSONArray("channels") ?: JSONArray()
            val channels = ArrayList<GltfAnimChannel>()
            var maxDuration = 0f

            for (cIdx in 0 until channelsJson.length()) {
                val chObj = channelsJson.getJSONObject(cIdx)
                val targetObj = chObj.optJSONObject("target") ?: continue
                val targetNode = targetObj.optInt("node", -1)
                if (targetNode !in parsedNodes.indices) continue

                val path = when (targetObj.optString("path")) {
                    "translation" -> AnimPath.TRANSLATION
                    "rotation" -> AnimPath.ROTATION
                    "scale" -> AnimPath.SCALE
                    else -> continue
                }

                val samplerIdx = chObj.optInt("sampler", -1)
                if (samplerIdx !in 0 until samplersJson.length()) continue
                val samplerObj = samplersJson.getJSONObject(samplerIdx)
                val inputAcc = samplerObj.optInt("input", -1)
                val outputAcc = samplerObj.optInt("output", -1)
                if (inputAcc < 0 || outputAcc < 0) continue

                val times = readFloatAttr(inputAcc, 1, accessors, bufferViews, bufferSlices)
                if (times.isEmpty()) continue
                val comps = if (path == AnimPath.ROTATION) 4 else 3
                val values = readFloatAttr(outputAcc, comps, accessors, bufferViews, bufferSlices)
                if (values.isEmpty()) continue

                val interp = when (samplerObj.optString("interpolation", "LINEAR")) {
                    "STEP" -> AnimInterp.STEP
                    "CUBICSPLINE" -> AnimInterp.CUBICSPLINE
                    else -> AnimInterp.LINEAR
                }

                val endT = times.last()
                if (endT > maxDuration) maxDuration = endT
                channels.add(GltfAnimChannel(targetNode, path, interp, times, values))
            }

            if (channels.isNotEmpty()) {
                val name = animObj.optString("name", "").ifBlank { "Clip ${aIdx + 1}" }
                parsedClips.add(GltfAnimationClip(name, maxDuration, channels))
            }
        }

        // Compute normalized stage transform across the full animation cycle (prevents floor clipping)
        val rawModel = AnimatedGltfModel(
            nodes = parsedNodes,
            rootNodes = rootNodes,
            meshes = parsedMeshes,
            skins = parsedSkins,
            animations = parsedClips,
            normalizationMatrix = GltfMath.identityMat4()
        )
        val norm = computeNormalizationMatrix(rawModel, targetHeightM)

        return GltfLoadResult.Success(
            AnimatedGltfModel(
                nodes = parsedNodes,
                rootNodes = rootNodes,
                meshes = parsedMeshes,
                skins = parsedSkins,
                animations = parsedClips,
                normalizationMatrix = norm.matrix,
                normalizedMin = norm.minBound,
                normalizedMax = norm.maxBound,
                radialBucketMaxR = norm.radialBucketMaxR,
                radialBucketMinY = norm.radialBucketMinY,
                groundEnvelopePoints = norm.groundEnvelopePoints
            )
        )
    }

    private class NormalizationInfo(
        val matrix: FloatArray,
        val minBound: Vec3,
        val maxBound: Vec3,
        val radialBucketMaxR: FloatArray,
        val radialBucketMinY: FloatArray,
        val groundEnvelopePoints: FloatArray
    )

    internal fun selectRobustFloorY(
        frameMinYs: FloatArray,
        globalMinY: Float,
        globalMaxY: Float
    ): Float {
        val sorted = frameMinYs.filter { it.isFinite() }.sorted()
        if (sorted.size < 5) return globalMinY
        val heightSpan = (globalMaxY - globalMinY).coerceAtLeast(1e-5f)
        val absMin = sorted.first()
        val p15 = sorted[(sorted.size * 0.15f).toInt().coerceIn(0, sorted.lastIndex)]
        val p40 = sorted[(sorted.size * 0.40f).toInt().coerceIn(0, sorted.lastIndex)]
        val hasFlatStandingPlateau = (p40 - p15) <= heightSpan * 0.025f
        val outlierDip = p15 - absMin
        return if (hasFlatStandingPlateau && outlierDip > 0f && outlierDip <= heightSpan * 0.045f) {
            p15
        } else {
            absMin
        }
    }

    private fun computeNormalizationMatrix(
        model: AnimatedGltfModel,
        targetHeightM: Float
    ): NormalizationInfo {
        val animator = GltfAnimator(model)
        val sampleTimes = if (model.animations.isNotEmpty() && model.animations[0].durationSec > 1e-4f) {
            val dur = model.animations[0].durationSec
            FloatArray(17) { i -> (dur * i) / 16f }
        } else {
            floatArrayOf(0f)
        }

        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        val frameMinYs = FloatArray(sampleTimes.size) { Float.POSITIVE_INFINITY }

        val sampledX = ArrayList<Float>(4096)
        val sampledY = ArrayList<Float>(4096)
        val sampledZ = ArrayList<Float>(4096)

        val skinMatsCache = HashMap<Int, Array<FloatArray>>()
        fun getSkinJointWorldMats(skinIdx: Int): Array<FloatArray> {
            return skinMatsCache.getOrPut(skinIdx) {
                val skin = model.skins[skinIdx]
                Array(skin.joints.size) { j ->
                    val m = FloatArray(16)
                    val nodeIdx = skin.joints[j]
                    if (nodeIdx in model.nodes.indices) {
                        OffAxisMath.multiplyMat4(m, animator.worldMatrices[nodeIdx], skin.inverseBindMatrices[j])
                    } else {
                        GltfMath.setIdentity(m)
                    }
                    m
                }
            }
        }

        val blendedMat = FloatArray(16)
        for ((frameIdx, tSample) in sampleTimes.withIndex()) {
            animator.evaluateAt(tSample)
            skinMatsCache.clear()
            var frameMinY = Float.POSITIVE_INFINITY

            for (node in model.nodes) {
                if (node.meshIndex !in model.meshes.indices) continue
                val mesh = model.meshes[node.meshIndex]
                val nodeWorld = animator.worldMatrices[node.index]
                val skinMats = if (node.skinIndex in model.skins.indices) getSkinJointWorldMats(node.skinIndex) else null

                for (prim in mesh.primitives) {
                    val step = max(1, prim.vertexCount / 3000)
                    val pos = prim.positions
                    val jArr = prim.joints
                    val wArr = prim.weights
                    val useSkin = skinMats != null && jArr != null && wArr != null

                    var v = 0
                    while (v < prim.vertexCount) {
                        val pOff = v * 3
                        val wp = if (useSkin) {
                            blendedMat.fill(0f)
                            val jBase = v * 4
                            for (k in 0 until 4) {
                                val w = wArr!![jBase + k]
                                if (w <= 0f) continue
                                val ji = jArr!![jBase + k].toInt() and 0xFFFF
                                val jm = skinMats!!.getOrNull(ji)
                                if (jm != null) {
                                    for (c in 0 until 16) blendedMat[c] += jm[c] * w
                                }
                            }
                            GltfMath.transformPos(blendedMat, pos[pOff], pos[pOff + 1], pos[pOff + 2])
                        } else {
                            GltfMath.transformPos(nodeWorld, pos[pOff], pos[pOff + 1], pos[pOff + 2])
                        }

                        if (wp.x < minX) minX = wp.x
                        if (wp.x > maxX) maxX = wp.x
                        if (wp.y < minY) minY = wp.y
                        if (wp.y > maxY) maxY = wp.y
                        if (wp.y < frameMinY) frameMinY = wp.y
                        if (wp.z < minZ) minZ = wp.z
                        if (wp.z > maxZ) maxZ = wp.z

                        sampledX.add(wp.x)
                        sampledY.add(wp.y)
                        sampledZ.add(wp.z)

                        v += step
                    }
                }
            }
            frameMinYs[frameIdx] = frameMinY
        }

        if (!minX.isFinite() || sampledX.isEmpty()) {
            return NormalizationInfo(
                matrix = GltfMath.identityMat4(),
                minBound = Vec3(-0.03f, 0f, -0.03f),
                maxBound = Vec3(0.03f, 0.085f, 0.03f),
                radialBucketMaxR = floatArrayOf(0.026f),
                radialBucketMinY = floatArrayOf(0f),
                groundEnvelopePoints = floatArrayOf(0f, 0f, 0f)
            )
        }

        val groundY = selectRobustFloorY(frameMinYs, minY, maxY)
        val centerX = (minX + maxX) * 0.5f
        val centerZ = (minZ + maxZ) * 0.5f
        val span = max(max(maxX - minX, maxY - groundY), maxZ - minZ).coerceAtLeast(1e-5f)
        val s = targetHeightM / span

        val normMat = floatArrayOf(
            s, 0f, 0f, 0f,
            0f, s, 0f, 0f,
            0f, 0f, s, 0f,
            -centerX * s, -groundY * s, -centerZ * s, 1f
        )
        val normMin = Vec3((minX - centerX) * s, (minY - groundY) * s, (minZ - centerZ) * s)
        val normMax = Vec3((maxX - centerX) * s, (maxY - groundY) * s, (maxZ - centerZ) * s)

        var rMax = 0f
        for (i in 0 until sampledX.size) {
            val r = hypot((sampledX[i] - centerX) * s, (sampledZ[i] - centerZ) * s)
            if (r > rMax) rMax = r
        }
        val safeRMax = rMax.coerceAtLeast(1e-5f)
        val bins = 16
        val bucketMinY = FloatArray(bins) { Float.POSITIVE_INFINITY }
        val bucketMaxR = FloatArray(bins) { 0f }

        val azBins = 36
        val radBins = 8
        val cellCount = azBins * radBins
        val cellMinY = FloatArray(cellCount) { Float.POSITIVE_INFINITY }
        val cellX = FloatArray(cellCount)
        val cellZ = FloatArray(cellCount)

        for (i in 0 until sampledX.size) {
            val nx = (sampledX[i] - centerX) * s
            val ny = (sampledY[i] - groundY) * s
            val nz = (sampledZ[i] - centerZ) * s
            val r = hypot(nx, nz)
            val bin = ((r / safeRMax) * (bins - 1e-4f)).toInt().coerceIn(0, bins - 1)
            if (ny < bucketMinY[bin]) bucketMinY[bin] = ny
            if (r > bucketMaxR[bin]) bucketMaxR[bin] = r

            val rBin = ((r / safeRMax) * (radBins - 1e-4f)).toInt().coerceIn(0, radBins - 1)
            val az = atan2(nz.toDouble(), nx.toDouble())
            val aBin = (((az + Math.PI) / (2.0 * Math.PI)) * azBins).toInt().coerceIn(0, azBins - 1)
            val idx = aBin * radBins + rBin
            if (ny < cellMinY[idx]) {
                cellMinY[idx] = ny
                cellX[idx] = nx
                cellZ[idx] = nz
            }
        }

        val envList = ArrayList<Float>(cellCount * 3)
        for (idx in 0 until cellCount) {
            if (cellMinY[idx].isFinite()) {
                envList.add(cellX[idx])
                envList.add(cellMinY[idx])
                envList.add(cellZ[idx])
            }
        }

        return NormalizationInfo(normMat, normMin, normMax, bucketMaxR, bucketMinY, envList.toFloatArray())
    }

    private fun hasDracoExtension(root: JSONObject): Boolean {
        val req = root.optJSONArray("extensionsRequired")
        if (req != null) {
            for (i in 0 until req.length()) {
                if (req.optString(i) == "KHR_draco_mesh_compression") return true
            }
        }
        return false
    }

    private fun decodeDataUri(uri: String?): ByteArray? {
        if (uri == null || !uri.startsWith("data:", ignoreCase = true)) return null
        val comma = uri.indexOf(',')
        if (comma < 0) return null
        val meta = uri.substring(0, comma)
        if (!meta.contains(";base64", ignoreCase = true)) return null
        return try {
            Base64.getDecoder().decode(uri.substring(comma + 1))
        } catch (_: Throwable) {
            null
        }
    }

    private fun convertStripToTriangles(indices: IntArray): IntArray {
        if (indices.size < 3) return IntArray(0)
        val out = IntArray((indices.size - 2) * 3)
        var cursor = 0
        for (i in 0 until indices.size - 2) {
            if ((i and 1) == 0) {
                out[cursor++] = indices[i]
                out[cursor++] = indices[i + 1]
                out[cursor++] = indices[i + 2]
            } else {
                out[cursor++] = indices[i + 1]
                out[cursor++] = indices[i]
                out[cursor++] = indices[i + 2]
            }
        }
        return out
    }

    private fun componentByteSize(componentType: Int): Int = when (componentType) {
        CT_BYTE, CT_UBYTE -> 1
        CT_SHORT, CT_USHORT -> 2
        CT_UINT, CT_FLOAT -> 4
        else -> 0
    }

    private fun readFloatAttr(
        accessorIdx: Int,
        expectedComps: Int,
        accessors: JSONArray,
        bufferViews: JSONArray,
        buffers: List<ByteBuffer>
    ): FloatArray {
        val acc = accessors.optJSONObject(accessorIdx) ?: return FloatArray(0)
        val bvIdx = acc.optInt("bufferView", -1)
        val count = acc.optInt("count", 0)
        if (count <= 0) return FloatArray(0)
        val compType = acc.optInt("componentType", CT_FLOAT)
        val compBytes = componentByteSize(compType)
        if (compBytes == 0) return FloatArray(0)
        val normalized = acc.optBoolean("normalized", false)

        if (bvIdx !in 0 until bufferViews.length()) {
            return FloatArray(count * expectedComps)
        }
        val bv = bufferViews.getJSONObject(bvIdx)
        val bin = buffers.getOrNull(bv.optInt("buffer", 0)) ?: return FloatArray(0)
        val baseOff = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
        val packedStride = expectedComps * compBytes
        val stride = bv.optInt("byteStride", packedStride).coerceAtLeast(packedStride)
        if (baseOff < 0 || baseOff + (count - 1) * stride + packedStride > bin.capacity()) {
            return FloatArray(0)
        }

        val dup = bin.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(count * expectedComps)
        for (i in 0 until count) {
            val rowOff = baseOff + i * stride
            val dstOff = i * expectedComps
            for (c in 0 until expectedComps) {
                val off = rowOff + c * compBytes
                out[dstOff + c] = when (compType) {
                    CT_FLOAT -> dup.getFloat(off)
                    CT_UBYTE -> {
                        val v = (dup.get(off).toInt() and 0xFF).toFloat()
                        if (normalized) v / 255f else v
                    }
                    CT_BYTE -> {
                        val v = dup.get(off).toFloat()
                        if (normalized) max(-1f, v / 127f) else v
                    }
                    CT_USHORT -> {
                        val v = (dup.getShort(off).toInt() and 0xFFFF).toFloat()
                        if (normalized) v / 65535f else v
                    }
                    CT_SHORT -> {
                        val v = dup.getShort(off).toFloat()
                        if (normalized) max(-1f, v / 32767f) else v
                    }
                    CT_UINT -> (dup.getInt(off).toLong() and 0xFFFFFFFFL).toFloat()
                    else -> 0f
                }
            }
        }
        return out
    }

    private fun readJointsAttr(
        accessorIdx: Int,
        accessors: JSONArray,
        bufferViews: JSONArray,
        buffers: List<ByteBuffer>
    ): ShortArray? {
        val acc = accessors.optJSONObject(accessorIdx) ?: return null
        val bvIdx = acc.optInt("bufferView", -1)
        if (bvIdx !in 0 until bufferViews.length()) return null
        val bv = bufferViews.getJSONObject(bvIdx)
        val bin = buffers.getOrNull(bv.optInt("buffer", 0)) ?: return null
        val count = acc.optInt("count", 0)
        if (count <= 0) return null
        val compType = acc.optInt("componentType", CT_UBYTE)
        val compBytes = componentByteSize(compType)
        if (compBytes != 1 && compBytes != 2) return null

        val baseOff = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
        val packed = 4 * compBytes
        val stride = bv.optInt("byteStride", packed).coerceAtLeast(packed)
        if (baseOff < 0 || baseOff + (count - 1) * stride + packed > bin.capacity()) return null

        val dup = bin.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val out = ShortArray(count * 4)
        for (i in 0 until count) {
            val rowOff = baseOff + i * stride
            val dstOff = i * 4
            for (c in 0 until 4) {
                val off = rowOff + c * compBytes
                out[dstOff + c] = when (compType) {
                    CT_UBYTE -> (dup.get(off).toInt() and 0xFF).toShort()
                    CT_USHORT -> dup.getShort(off)
                    else -> 0
                }
            }
        }
        return out
    }

    private fun readIndexList(
        accessorIdx: Int,
        accessors: JSONArray,
        bufferViews: JSONArray,
        buffers: List<ByteBuffer>
    ): IntArray {
        val acc = accessors.optJSONObject(accessorIdx) ?: return IntArray(0)
        val bvIdx = acc.optInt("bufferView", -1)
        if (bvIdx !in 0 until bufferViews.length()) return IntArray(0)
        val bv = bufferViews.getJSONObject(bvIdx)
        val bin = buffers.getOrNull(bv.optInt("buffer", 0)) ?: return IntArray(0)
        val count = acc.optInt("count", 0)
        if (count <= 0) return IntArray(0)
        val compType = acc.optInt("componentType", CT_USHORT)
        val elemBytes = when (compType) {
            CT_UBYTE -> 1
            CT_USHORT -> 2
            CT_UINT -> 4
            else -> return IntArray(0)
        }
        val baseOff = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
        val stride = bv.optInt("byteStride", elemBytes).coerceAtLeast(elemBytes)
        if (baseOff < 0 || baseOff + (count - 1) * stride + elemBytes > bin.capacity()) return IntArray(0)

        val dup = bin.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(count) { i ->
            val pos = baseOff + i * stride
            when (compType) {
                CT_UBYTE -> dup.get(pos).toInt() and 0xFF
                CT_USHORT -> dup.getShort(pos).toInt() and 0xFFFF
                else -> dup.getInt(pos)
            }
        }
    }

    private fun decodeScaledBitmap(imgBytes: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size, opts)
        val maxDim = max(opts.outWidth, opts.outHeight)
        var sample = 1
        while (maxDim / sample > 1024) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size, decodeOpts)
    }
}
