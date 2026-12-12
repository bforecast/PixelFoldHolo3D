package com.pixelfold.holo3d.library

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.pixelfold.holo3d.render.AnimatedGltfModel
import com.pixelfold.holo3d.render.GlbLoader
import com.pixelfold.holo3d.render.GltfLoadResult
import com.pixelfold.holo3d.render.MeshData
import com.pixelfold.holo3d.render.ObjLoader
import com.pixelfold.holo3d.sketchfab.SketchfabModelSummary
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

data class SavedModelEntry(
    val id: String,
    val name: String,
    val source: String, // "sketchfab" | "local"
    val sourceUid: String?,
    val format: String, // "glb" | "gltf_dir" | "obj"
    val relativePath: String,
    val thumbnailPath: String?,
    val isAnimated: Boolean,
    val sizeBytes: Long,
    val savedAtMs: Long
)

sealed class LoadedLibraryAsset {
    data class AnimatedGltf(val model: AnimatedGltfModel) : LoadedLibraryAsset()
    data class StaticObj(val mesh: MeshData) : LoadedLibraryAsset()
    data class Error(val message: String) : LoadedLibraryAsset()
}

data class SavedSketchfabBundle(
    val entry: SavedModelEntry,
    val loadedModel: AnimatedGltfModel
)

class ModelLibraryRepository(private val context: Context) {

    private val rootDir: File = File(context.filesDir, "models").apply { mkdirs() }
    private val indexFile: File = File(rootDir, "index.json")

    @Synchronized
    fun listEntries(): List<SavedModelEntry> {
        val raw = readIndexLocked()
        val valid = raw.filter { File(rootDir, it.relativePath).exists() }
        if (valid.size != raw.size) {
            writeIndexLocked(valid)
        }
        return valid.sortedByDescending { it.savedAtMs }
    }

    @Synchronized
    fun findBySourceUid(uid: String): SavedModelEntry? {
        return listEntries().firstOrNull { it.sourceUid.equals(uid, ignoreCase = true) }
    }

    @Synchronized
    fun saveSketchfabModel(
        summary: SketchfabModelSummary,
        format: String,
        downloadedFile: File,
        thumbBytes: ByteArray?
    ): Result<SavedModelEntry> = saveSketchfabModelAndLoad(
        summary = summary,
        format = format,
        downloadedFile = downloadedFile,
        thumbBytes = thumbBytes
    ).map { bundle ->
        bundle.loadedModel.recycleBitmaps()
        bundle.entry
    }

    @Synchronized
    fun saveSketchfabModelAndLoad(
        summary: SketchfabModelSummary,
        format: String,
        downloadedFile: File,
        thumbBytes: ByteArray?
    ): Result<SavedSketchfabBundle> = runCatching {
        val id = "sf_${summary.uid.lowercase()}"
        val entryDir = File(rootDir, id)
        entryDir.deleteRecursively()
        entryDir.mkdirs()

        val savedFormat: String
        val relPath: String
        val loadedModel: AnimatedGltfModel
        val finalSizeBytes: Long

        val first4 = ByteArray(4)
        FileInputStream(downloadedFile).use { it.read(first4) }
        val isZipPayload = format.equals("gltf", ignoreCase = true) || GlbLoader.isZipBytes(first4)

        if (!isZipPayload) {
            val outGlb = File(entryDir, "model.glb")
            if (!downloadedFile.renameTo(outGlb)) {
                downloadedFile.copyTo(outGlb, overwrite = true)
            }
            when (val loaded = GlbLoader.loadAnimatedFromGlbBytes(outGlb.readBytes())) {
                is GltfLoadResult.Error -> {
                    entryDir.deleteRecursively()
                    throw IOException(loaded.message)
                }
                is GltfLoadResult.Success -> {
                    loadedModel = loaded.model
                }
            }
            savedFormat = "glb"
            relPath = "$id/model.glb"
            finalSizeBytes = outGlb.length()
        } else {
            val gltfDir = File(entryDir, "gltf")
            safeUnzip(downloadedFile, gltfDir)
            when (val loaded = GlbLoader.loadAnimatedFromDirectory(gltfDir)) {
                is GltfLoadResult.Error -> {
                    entryDir.deleteRecursively()
                    throw IOException(loaded.message)
                }
                is GltfLoadResult.Success -> {
                    loadedModel = loaded.model
                }
            }
            savedFormat = "gltf_dir"
            relPath = "$id/gltf"
            finalSizeBytes = dirSizeBytes(gltfDir)
        }

        val thumbRel: String? = if (thumbBytes != null && thumbBytes.isNotEmpty()) {
            val tf = File(entryDir, "thumb.jpg")
            tf.writeBytes(thumbBytes)
            "$id/thumb.jpg"
        } else {
            null
        }

        val entry = SavedModelEntry(
            id = id,
            name = summary.name.ifBlank { summary.uid.take(8) },
            source = "sketchfab",
            sourceUid = summary.uid.lowercase(),
            format = savedFormat,
            relativePath = relPath,
            thumbnailPath = thumbRel,
            isAnimated = loadedModel.hasAnimations || summary.isAnimated,
            sizeBytes = finalSizeBytes,
            savedAtMs = System.currentTimeMillis()
        )

        upsertIndexLocked(entry)
        SavedSketchfabBundle(entry = entry, loadedModel = loadedModel)
    }

    @Synchronized
    fun saveLocalImport(uri: Uri): Result<SavedModelEntry> = runCatching {
        val rawName = queryDisplayName(uri) ?: "Custom 3D"
        val cleanName = rawName.substringBeforeLast('.').ifBlank { "Custom 3D" }
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("无法读取所选文件")

        val ts = System.currentTimeMillis()
        val id = "local_$ts"
        val entryDir = File(rootDir, id).apply { mkdirs() }

        val savedFormat: String
        val relPath: String
        val isAnimated: Boolean
        val sizeBytes: Long

        when {
            GlbLoader.isGlbBytes(bytes) -> {
                val res = GlbLoader.loadAnimatedFromGlbBytes(bytes)
                when (res) {
                    is GltfLoadResult.Error -> {
                        entryDir.deleteRecursively()
                        throw IOException(res.message)
                    }
                    is GltfLoadResult.Success -> {
                        isAnimated = res.model.hasAnimations
                        res.model.recycleBitmaps()
                    }
                }
                val outGlb = File(entryDir, "model.glb")
                outGlb.writeBytes(bytes)
                savedFormat = "glb"
                relPath = "$id/model.glb"
                sizeBytes = outGlb.length()
            }

            GlbLoader.isZipBytes(bytes) -> {
                val gltfDir = File(entryDir, "gltf")
                val tmpZip = File(entryDir, "import.zip")
                tmpZip.writeBytes(bytes)
                try {
                    safeUnzip(tmpZip, gltfDir)
                } finally {
                    tmpZip.delete()
                }
                val res = GlbLoader.loadAnimatedFromDirectory(gltfDir)
                when (res) {
                    is GltfLoadResult.Error -> {
                        entryDir.deleteRecursively()
                        throw IOException(res.message)
                    }
                    is GltfLoadResult.Success -> {
                        isAnimated = res.model.hasAnimations
                        res.model.recycleBitmaps()
                    }
                }
                savedFormat = "gltf_dir"
                relPath = "$id/gltf"
                sizeBytes = dirSizeBytes(gltfDir)
            }

            else -> {
                val objMesh = ObjLoader.loadFromUri(context, uri)
                if (objMesh == null) {
                    entryDir.deleteRecursively()
                    throw IOException("仅支持 .glb、glTF .zip 或 .obj 3D 模型")
                }
                val outObj = File(entryDir, "model.obj")
                outObj.writeBytes(bytes)
                savedFormat = "obj"
                relPath = "$id/model.obj"
                isAnimated = false
                sizeBytes = outObj.length()
            }
        }

        val entry = SavedModelEntry(
            id = id,
            name = cleanName,
            source = "local",
            sourceUid = null,
            format = savedFormat,
            relativePath = relPath,
            thumbnailPath = null,
            isAnimated = isAnimated,
            sizeBytes = sizeBytes,
            savedAtMs = ts
        )
        upsertIndexLocked(entry)
        entry
    }

    fun loadEntry(entry: SavedModelEntry): LoadedLibraryAsset {
        val target = File(rootDir, entry.relativePath)
        if (!target.exists()) {
            return LoadedLibraryAsset.Error("模型缓存文件已丢失")
        }
        return when (entry.format) {
            "glb" -> when (val res = GlbLoader.loadAnimatedFromGlbBytes(target.readBytes())) {
                is GltfLoadResult.Success -> LoadedLibraryAsset.AnimatedGltf(res.model)
                is GltfLoadResult.Error -> LoadedLibraryAsset.Error(res.message)
            }

            "gltf_dir" -> when (val res = GlbLoader.loadAnimatedFromDirectory(target)) {
                is GltfLoadResult.Success -> LoadedLibraryAsset.AnimatedGltf(res.model)
                is GltfLoadResult.Error -> LoadedLibraryAsset.Error(res.message)
            }

            "obj" -> {
                val mesh = ObjLoader.loadFromUri(context, Uri.fromFile(target))
                if (mesh != null) LoadedLibraryAsset.StaticObj(mesh)
                else LoadedLibraryAsset.Error("OBJ 网格读取失败")
            }

            else -> LoadedLibraryAsset.Error("未知模型格式: ${entry.format}")
        }
    }

    fun resolveThumbnailFile(entry: SavedModelEntry): File? {
        val rel = entry.thumbnailPath ?: return null
        val f = File(rootDir, rel)
        return if (f.isFile) f else null
    }

    @Synchronized
    fun deleteEntry(id: String): Boolean {
        val existing = readIndexLocked()
        val updated = existing.filterNot { it.id == id }
        val entryDir = File(rootDir, id)
        if (entryDir.exists()) {
            entryDir.deleteRecursively()
        }
        writeIndexLocked(updated)
        return updated.size != existing.size
    }

    private fun safeUnzip(zipFile: File, targetDir: File) {
        targetDir.mkdirs()
        val canonicalTarget = targetDir.canonicalPath
        var totalBytes = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 64 * 1024)).use { zis ->
            val buf = ByteArray(64 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                val canonOut = outFile.canonicalPath
                if (!canonOut.startsWith(canonicalTarget + File.separator) && canonOut != canonicalTarget) {
                    throw IOException("非法的压缩包路径: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { fos ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            totalBytes += n
                            if (totalBytes > 200L * 1024L * 1024L) {
                                throw IOException("解压模型体积超过 200 MB 限制")
                            }
                            fos.write(buf, 0, n)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun dirSizeBytes(dir: File): Long {
        var sum = 0L
        dir.walkTopDown().forEach { if (it.isFile) sum += it.length() }
        return sum
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Throwable) {
            null
        } ?: uri.lastPathSegment
    }

    private fun upsertIndexLocked(entry: SavedModelEntry) {
        val current = readIndexLocked().filterNot { it.id == entry.id } + entry
        writeIndexLocked(current)
    }

    private fun readIndexLocked(): List<SavedModelEntry> {
        if (!indexFile.isFile) return emptyList()
        return try {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            val out = ArrayList<SavedModelEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    SavedModelEntry(
                        id = o.optString("id"),
                        name = o.optString("name", "Model"),
                        source = o.optString("source", "local"),
                        sourceUid = o.optString("sourceUid", "").takeIf { it.isNotEmpty() },
                        format = o.optString("format"),
                        relativePath = o.optString("relativePath"),
                        thumbnailPath = o.optString("thumbnailPath", "").takeIf { it.isNotEmpty() },
                        isAnimated = o.optBoolean("isAnimated", false),
                        sizeBytes = o.optLong("sizeBytes", 0L),
                        savedAtMs = o.optLong("savedAtMs", 0L)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeIndexLocked(entries: List<SavedModelEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("name", e.name)
                    put("source", e.source)
                    if (e.sourceUid != null) put("sourceUid", e.sourceUid)
                    put("format", e.format)
                    put("relativePath", e.relativePath)
                    if (e.thumbnailPath != null) put("thumbnailPath", e.thumbnailPath)
                    put("isAnimated", e.isAnimated)
                    put("sizeBytes", e.sizeBytes)
                    put("savedAtMs", e.savedAtMs)
                }
            )
        }
        val tmp = File(rootDir, "index.json.tmp")
        tmp.writeText(arr.toString(2), Charsets.UTF_8)
        if (indexFile.exists()) indexFile.delete()
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(arr.toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
