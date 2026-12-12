package com.pixelfold.holo3d.sketchfab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

object SketchfabClient {

    private const val API_BASE = "https://api.sketchfab.com/v3"
    private const val USER_AGENT = "PixelFoldHolo3D/1.0 (Android)"
    const val MAX_DOWNLOAD_BYTES = 120L * 1024L * 1024L
    private const val PARALLEL_THRESHOLD_BYTES = 256L * 1024L
    private const val IO_BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 120L
    private const val CHUNK_READ_TIMEOUT_MS = 20_000

    init {
        runCatching { System.setProperty("http.maxConnections", "16") }
    }

    internal fun computeStreamCount(totalBytes: Long): Int = when {
        totalBytes < PARALLEL_THRESHOLD_BYTES -> 1
        totalBytes < 1_500_000L -> 6
        else -> 8
    }

    private val PURE_UID_REGEX = Regex("^[0-9a-fA-F]{32}$")
    private val SLUG_UID_REGEX = Regex("(?:/3d-models/[^/?#]*-|/models/)([0-9a-fA-F]{32})(?:/|$)")
    private val ANY_32HEX_IN_PATH = Regex("(?:^|[/-])([0-9a-fA-F]{32})(?:[/?#]|$)")

    internal fun parseContentRangeTotal(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return -1L
        val slashIdx = contentRange.lastIndexOf('/')
        if (slashIdx < 0 || slashIdx >= contentRange.length - 1) return -1L
        val totalPart = contentRange.substring(slashIdx + 1).trim()
        if (totalPart == "*") return -1L
        return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: -1L
    }

    internal fun computeChunkRanges(totalBytes: Long, streamCount: Int): List<LongRange> {
        if (totalBytes <= 0L) return emptyList()
        val count = streamCount.coerceAtLeast(1).toLong().coerceAtMost(totalBytes)
        val chunkSize = totalBytes / count
        val out = ArrayList<LongRange>(count.toInt())
        var start = 0L
        for (i in 0 until count.toInt()) {
            val end = if (i == count.toInt() - 1) totalBytes - 1L else (start + chunkSize - 1L)
            out.add(start..end)
            start = end + 1L
        }
        return out
    }

    fun extractModelUid(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        if (PURE_UID_REGEX.matches(trimmed)) return trimmed.lowercase()

        val cleaned = trimmed.substringBefore('?').substringBefore('#')
        SLUG_UID_REGEX.find(cleaned)?.let { match ->
            return match.groupValues[1].lowercase()
        }
        if (cleaned.contains("sketchfab.com", ignoreCase = true)) {
            ANY_32HEX_IN_PATH.find(cleaned)?.let { match ->
                return match.groupValues[1].lowercase()
            }
        }
        return null
    }

    fun parseSearchResponse(json: String): SketchfabSearchResult {
        val root = JSONObject(json)
        val results = root.optJSONArray("results")
        val items = ArrayList<SketchfabModelSummary>(results?.length() ?: 0)
        if (results != null) {
            for (i in 0 until results.length()) {
                val obj = results.optJSONObject(i) ?: continue
                items.add(parseModelSummary(obj))
            }
        }
        val nextUrl = if (root.has("next") && !root.isNull("next")) {
            root.optString("next", "").takeIf { it.isNotBlank() }
        } else {
            null
        }
        return SketchfabSearchResult(items = items, nextUrl = nextUrl)
    }

    fun parseModelSummary(obj: JSONObject): SketchfabModelSummary {
        val uid = obj.optString("uid", "").lowercase()
        val name = obj.optString("name", "Untitled").ifBlank { "Untitled" }
        val userObj = obj.optJSONObject("user")
        val author = userObj?.optString("displayName", "")?.ifBlank {
            userObj.optString("username", "Creator")
        } ?: "Creator"

        val thumbsObj = obj.optJSONObject("thumbnails")
        val imagesArr = thumbsObj?.optJSONArray("images")
        var bestThumb: String? = null
        var bestDiff = Int.MAX_VALUE
        if (imagesArr != null) {
            for (i in 0 until imagesArr.length()) {
                val img = imagesArr.optJSONObject(i) ?: continue
                val url = img.optString("url", "")
                if (url.isBlank()) continue
                val width = img.optInt("width", 0)
                val diff = abs(width - 320)
                if (bestThumb == null || diff < bestDiff) {
                    bestThumb = url
                    bestDiff = diff
                }
            }
        }

        val licenseObj = obj.optJSONObject("license")
        val licenseLabel = licenseObj?.optString("label", "") ?: ""

        return SketchfabModelSummary(
            uid = uid,
            name = name,
            author = author,
            thumbnailUrl = bestThumb,
            faceCount = obj.optInt("faceCount", 0),
            animationCount = obj.optInt("animationCount", 0),
            isDownloadable = obj.optBoolean("isDownloadable", false),
            licenseLabel = licenseLabel
        )
    }

    fun parseDownloadResponse(json: String): SketchfabDownloadInfo? {
        val root = JSONObject(json)
        val glbBlock = root.optJSONObject("glb")
        val glbUrl = glbBlock?.optString("url", "")?.takeIf { it.isNotBlank() }
        val glbSize = glbBlock?.optLong("size", 0L) ?: 0L

        val gltfBlock = root.optJSONObject("gltf")
        val gltfUrl = gltfBlock?.optString("url", "")?.takeIf { it.isNotBlank() }
        val gltfSize = gltfBlock?.optLong("size", 0L) ?: 0L

        return when {
            glbUrl != null && gltfUrl != null -> {
                if (glbSize > 0L && gltfSize > 0L && gltfSize * 10L < glbSize * 7L) {
                    SketchfabDownloadInfo("gltf", gltfUrl, gltfSize)
                } else {
                    SketchfabDownloadInfo("glb", glbUrl, glbSize)
                }
            }
            glbUrl != null -> SketchfabDownloadInfo("glb", glbUrl, glbSize)
            gltfUrl != null -> SketchfabDownloadInfo("gltf", gltfUrl, gltfSize)
            else -> null
        }
    }

    suspend fun searchModels(
        query: String,
        animatedOnly: Boolean,
        nextUrl: String? = null
    ): Result<SketchfabSearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val urlStr = nextUrl ?: buildString {
                append("$API_BASE/search?type=models&downloadable=true&count=20")
                if (animatedOnly) append("&animated=true")
                val q = query.trim()
                if (q.isNotEmpty()) {
                    append("&q=").append(URLEncoder.encode(q, "UTF-8"))
                } else {
                    append("&sort_by=-likeCount")
                }
            }
            val (code, body) = httpGetText(urlStr, authHeader = null)
            if (code !in 200..299) {
                throw IOException("Sketchfab 搜索失败 (HTTP $code)")
            }
            parseSearchResponse(body)
        }
    }

    suspend fun fetchModelSummary(uid: String): Result<SketchfabModelSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val (code, body) = httpGetText("$API_BASE/models/$uid", authHeader = null)
            if (code == 404) throw IOException("未找到该 Sketchfab 模型 ($uid)")
            if (code !in 200..299) throw IOException("获取模型信息失败 (HTTP $code)")
            parseModelSummary(JSONObject(body))
        }
    }

    suspend fun verifyToken(rawToken: String): Result<SketchfabUser> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = rawToken.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("请输入 Sketchfab API Token")

            val (code, body) = executeWithTokenFallback("$API_BASE/me", trimmed)
            when {
                code in 200..299 -> {
                    val obj = JSONObject(body)
                    val username = obj.optString("username", "user")
                    val displayName = obj.optString("displayName", "").ifBlank { username }
                    SketchfabUser(username = username, displayName = displayName)
                }
                code == 401 -> throw IOException("Token 无效或已过期，请检查是否复制完整")
                else -> throw IOException("验证失败 (HTTP $code)")
            }
        }
    }

    suspend fun requestDownloadInfo(
        uid: String,
        rawToken: String
    ): Result<SketchfabDownloadInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = rawToken.trim()
            if (trimmed.isEmpty()) throw IllegalStateException("请先配置 Sketchfab API Token")

            val (code, body) = executeWithTokenFallback("$API_BASE/models/$uid/download", trimmed)
            when (code) {
                in 200..299 -> {
                    parseDownloadResponse(body)
                        ?: throw IOException("该模型未提供 glTF/GLB 下载格式")
                }
                401 -> throw IOException("Token 认证失败或无下载权限（部分账号需使用具备下载权限的 Token/OAuth 令牌）")
                403 -> throw IOException("该模型不可免费下载或无访问权限 (403)")
                404 -> throw IOException("未找到该模型的下载包 (404)")
                429 -> throw IOException("请求过于频繁，请稍后再试 (429)")
                else -> throw IOException("请求下载链接失败 (HTTP $code)")
            }
        }
    }

    suspend fun downloadBytes(url: String, maxBytes: Int = 2 * 1024 * 1024): ByteArray? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return@withContext null
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return@withContext null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun downloadFile(
        url: String,
        destFile: File,
        expectedSizeBytes: Long = 0L,
        onProgress: (downloadedBytes: Long, totalBytes: Long, activeStreams: Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            destFile.parentFile?.mkdirs()
            var probeConn: HttpURLConnection? = null
            try {
                // Probe Range capability using a GET 0-0 request (presigned S3 URLs reject HEAD with 403)
                val conn = openDownloadConnection(url, rangeHeader = "bytes=0-0")
                probeConn = conn
                val code = conn.responseCode
                when {
                    code == HttpURLConnection.HTTP_PARTIAL -> {
                        val contentRangeTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"))
                        val totalBytes = if (contentRangeTotal > 0L) contentRangeTotal else expectedSizeBytes
                        if (totalBytes > MAX_DOWNLOAD_BYTES) {
                            throw IOException("模型体积超过 120 MB 限制")
                        }
                        runCatching { conn.inputStream?.close() }
                        conn.disconnect()
                        probeConn = null

                        val streams = computeStreamCount(totalBytes)
                        if (streams > 1) {
                            downloadParallelRanges(url, destFile, totalBytes, streams, onProgress)
                        } else {
                            downloadSingleStream(url, destFile, totalBytes, onProgress)
                        }
                    }
                    code in 200..299 -> {
                        val connLen = conn.contentLengthLong
                        val totalBytes = if (connLen > 0L) connLen else expectedSizeBytes
                        if (totalBytes > MAX_DOWNLOAD_BYTES) {
                            throw IOException("模型体积超过 120 MB 限制")
                        }
                        streamConnectionToFile(conn.inputStream, destFile, totalBytes, onProgress)
                    }
                    else -> throw IOException("模型文件下载失败 (HTTP $code)")
                }
                Result.success(destFile)
            } finally {
                probeConn?.disconnect()
            }
        } catch (ce: CancellationException) {
            destFile.delete()
            throw ce
        } catch (t: Throwable) {
            destFile.delete()
            Result.failure(t)
        }
    }

    private fun openDownloadConnection(
        url: String,
        rangeHeader: String? = null,
        readTimeoutMs: Int = 45_000
    ): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", USER_AGENT)
            if (rangeHeader != null) {
                setRequestProperty("Range", rangeHeader)
            }
        }
    }

    private suspend fun downloadSingleStream(
        url: String,
        destFile: File,
        expectedTotal: Long,
        onProgress: (Long, Long, Int) -> Unit
    ) {
        var conn: HttpURLConnection? = null
        try {
            conn = openDownloadConnection(url)
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("模型文件下载失败 (HTTP $code)")
            }
            val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: expectedTotal
            if (totalBytes > MAX_DOWNLOAD_BYTES) {
                throw IOException("模型体积超过 120 MB 限制")
            }
            streamConnectionToFile(conn.inputStream, destFile, totalBytes, onProgress)
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun streamConnectionToFile(
        rawInput: InputStream,
        destFile: File,
        totalBytes: Long,
        onProgress: (Long, Long, Int) -> Unit
    ) {
        BufferedInputStream(rawInput, IO_BUFFER_BYTES).use { input ->
            BufferedOutputStream(FileOutputStream(destFile), IO_BUFFER_BYTES).use { output ->
                val buf = ByteArray(IO_BUFFER_BYTES)
                var total = 0L
                var lastReportMs = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_DOWNLOAD_BYTES) {
                        throw IOException("模型体积超过 120 MB 限制")
                    }
                    output.write(buf, 0, n)
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastReportMs >= PROGRESS_INTERVAL_MS) {
                        lastReportMs = nowMs
                        onProgress(total, totalBytes, 1)
                    }
                }
                output.flush()
                onProgress(total, if (totalBytes > 0L) totalBytes else total, 1)
            }
        }
    }

    private suspend fun downloadParallelRanges(
        url: String,
        destFile: File,
        totalBytes: Long,
        streamCount: Int,
        onProgress: (Long, Long, Int) -> Unit
    ) {
        RandomAccessFile(destFile, "rw").use { it.setLength(totalBytes) }
        val ranges = computeChunkRanges(totalBytes, streamCount)
        val downloaded = AtomicLong(0L)
        val lastReportMs = AtomicLong(0L)
        onProgress(0L, totalBytes, streamCount)

        coroutineScope {
            ranges.map { range ->
                async(Dispatchers.IO) {
                    downloadRangeWithRetry(
                        url = url,
                        destFile = destFile,
                        range = range,
                        totalBytes = totalBytes,
                        streamCount = streamCount,
                        downloaded = downloaded,
                        lastReportMs = lastReportMs,
                        onProgress = onProgress
                    )
                }
            }.awaitAll()
        }
        onProgress(totalBytes, totalBytes, streamCount)
    }

    private suspend fun downloadRangeWithRetry(
        url: String,
        destFile: File,
        range: LongRange,
        totalBytes: Long,
        streamCount: Int,
        downloaded: AtomicLong,
        lastReportMs: AtomicLong,
        onProgress: (Long, Long, Int) -> Unit
    ) {
        var attempt = 0
        while (true) {
            var attemptBytes = 0L
            var conn: HttpURLConnection? = null
            try {
                conn = openDownloadConnection(
                    url = url,
                    rangeHeader = "bytes=${range.first}-${range.last}",
                    readTimeoutMs = CHUNK_READ_TIMEOUT_MS
                )
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_PARTIAL) {
                    throw IOException("分片下载未返回 206 (HTTP $code)")
                }
                val expectedLen = range.last - range.first + 1L
                BufferedInputStream(conn.inputStream, IO_BUFFER_BYTES).use { input ->
                    RandomAccessFile(destFile, "rw").use { raf ->
                        raf.seek(range.first)
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            raf.write(buf, 0, n)
                            attemptBytes += n
                            val totalDone = downloaded.addAndGet(n.toLong())
                            val nowMs = System.currentTimeMillis()
                            val prevMs = lastReportMs.get()
                            if (nowMs - prevMs >= PROGRESS_INTERVAL_MS && lastReportMs.compareAndSet(prevMs, nowMs)) {
                                onProgress(totalDone, totalBytes, streamCount)
                            }
                        }
                    }
                }
                if (attemptBytes != expectedLen) {
                    throw IOException("分片字节不完整: $attemptBytes / $expectedLen")
                }
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                if (attemptBytes > 0L) {
                    downloaded.addAndGet(-attemptBytes)
                }
                attempt++
                if (attempt > 2) throw io
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun executeWithTokenFallback(urlStr: String, trimmedToken: String): Pair<Int, String> {
        val hasExplicitScheme = trimmedToken.startsWith("Token ", ignoreCase = true) ||
            trimmedToken.startsWith("Bearer ", ignoreCase = true)
        val firstAuth = if (hasExplicitScheme) trimmedToken else "Token $trimmedToken"
        val firstRes = httpGetText(urlStr, firstAuth)
        if (firstRes.first != 401 || hasExplicitScheme) {
            return firstRes
        }
        return httpGetText(urlStr, "Bearer $trimmedToken")
    }

    private fun httpGetText(urlStr: String, authHeader: String?): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", USER_AGENT)
                if (!authHeader.isNullOrBlank()) {
                    setRequestProperty("Authorization", authHeader)
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to body
        } finally {
            conn?.disconnect()
        }
    }
}
