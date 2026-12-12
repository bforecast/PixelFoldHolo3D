package com.pixelfold.holo3d.sketchfab

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SketchfabClientTest {

    @Test
    fun `extractModelUid parses various Sketchfab URL formats and rejects invalid input`() {
        val uid = "095bc65f43f941569c19affb79bfe1f8"
        assertEquals(uid, SketchfabClient.extractModelUid(uid))
        assertEquals(uid, SketchfabClient.extractModelUid("https://sketchfab.com/3d-models/coca-cola-can-$uid"))
        assertEquals(uid, SketchfabClient.extractModelUid("https://sketchfab.com/models/$uid/embed?autostart=1"))
        assertEquals(uid, SketchfabClient.extractModelUid("https://sketchfab.com/3d-models/UPPER-CASE-095BC65F43F941569C19AFFB79BFE1F8?foo=bar"))
        assertNull(SketchfabClient.extractModelUid("animated robot"))
        assertNull(SketchfabClient.extractModelUid(""))
    }

    @Test
    fun `parseSearchResponse extracts model metadata, animation count, and thumbnail`() {
        val json = """
            {
              "next": "https://api.sketchfab.com/v3/search?cursor=abc",
              "results": [{
                "uid": "abcdef0123456789abcdef0123456789",
                "name": "Dancing Bot",
                "faceCount": 14200,
                "animationCount": 3,
                "isDownloadable": true,
                "user": {"displayName": "MechMaker"},
                "license": {"label": "CC Attribution"},
                "thumbnails": {
                  "images": [
                    {"width": 100, "url": "https://img/small.jpg"},
                    {"width": 320, "url": "https://img/med.jpg"},
                    {"width": 1024, "url": "https://img/large.jpg"}
                  ]
                }
              }]
            }
        """.trimIndent()

        val parsed = SketchfabClient.parseSearchResponse(json)
        assertEquals("https://api.sketchfab.com/v3/search?cursor=abc", parsed.nextUrl)
        assertEquals(1, parsed.items.size)
        val item = parsed.items[0]
        assertEquals("Dancing Bot", item.name)
        assertEquals("MechMaker", item.author)
        assertEquals(3, item.animationCount)
        assertTrue(item.isAnimated)
        assertTrue(item.isDownloadable)
        assertEquals("https://img/med.jpg", item.thumbnailUrl)
    }

    @Test
    fun `parseDownloadResponse prefers glb over gltf and handles gltf fallback`() {
        val bothJson = """
            {
              "glb": {"url": "https://cdn/model.glb", "size": 12345},
              "gltf": {"url": "https://cdn/scene.zip", "size": 67890}
            }
        """.trimIndent()
        val info1 = SketchfabClient.parseDownloadResponse(bothJson)
        assertNotNull(info1)
        assertEquals("glb", info1!!.format)
        assertEquals("https://cdn/model.glb", info1.url)

        val gltfOnlyJson = """
            {
              "gltf": {"url": "https://cdn/scene.zip", "size": 67890},
              "usdz": {"url": "https://cdn/model.usdz", "size": 999}
            }
        """.trimIndent()
        val info2 = SketchfabClient.parseDownloadResponse(gltfOnlyJson)
        assertNotNull(info2)
        assertEquals("gltf", info2!!.format)
        assertEquals(67890L, info2.sizeBytes)

        val gltfSmallerJson = """
            {
              "glb": {"url": "https://cdn/huge.glb", "size": 20000000},
              "gltf": {"url": "https://cdn/compact.zip", "size": 10000000}
            }
        """.trimIndent()
        val info3 = SketchfabClient.parseDownloadResponse(gltfSmallerJson)
        assertNotNull(info3)
        assertEquals("gltf", info3!!.format)
        assertEquals("https://cdn/compact.zip", info3.url)

        assertFalse(SketchfabClient.parseDownloadResponse("""{"usdz": {"url": "https://cdn/a.usdz"}}""") != null)
    }

    @Test
    fun `parseContentRangeTotal and computeChunkRanges partition payload accurately`() {
        assertEquals(2097152L, SketchfabClient.parseContentRangeTotal("bytes 0-0/2097152"))
        assertEquals(123L, SketchfabClient.parseContentRangeTotal("bytes 0-122/123"))
        assertEquals(-1L, SketchfabClient.parseContentRangeTotal("bytes 0-0/*"))
        assertEquals(-1L, SketchfabClient.parseContentRangeTotal(null))

        val ranges = SketchfabClient.computeChunkRanges(totalBytes = 1001L, streamCount = 8)
        assertEquals(8, ranges.size)
        assertEquals(0L, ranges.first().first)
        assertEquals(1000L, ranges.last().last)
        for (i in 0 until ranges.size - 1) {
            assertEquals(ranges[i].last + 1L, ranges[i + 1].first)
        }
        val covered = ranges.sumOf { it.last - it.first + 1L }
        assertEquals(1001L, covered)

        assertEquals(1, SketchfabClient.computeStreamCount(100_000L))
        assertEquals(6, SketchfabClient.computeStreamCount(700_000L))
        assertEquals(8, SketchfabClient.computeStreamCount(2_100_000L))
    }

    @Test
    fun `downloadFile splits large Range responses into parallel streams and handles 200 fallback`() {
        val payloadLarge = ByteArray(2_100_000) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val payloadMed = ByteArray(700_000) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val rangeRequests = AtomicInteger(0)
        val running = AtomicBoolean(true)
        val pool = Executors.newCachedThreadPool()
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))

        val acceptThread = Thread {
            while (running.get()) {
                val sock = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                pool.execute {
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                        val requestLine = reader.readLine() ?: return@execute
                        val path = requestLine.split(" ").getOrNull(1) ?: "/"
                        var rangeHdr: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHdr = line.substringAfter(':').trim()
                            }
                        }

                        val activePayload = if (path == "/med.glb") payloadMed else payloadLarge
                        val out = s.getOutputStream()
                        if ((path == "/parallel.glb" || path == "/med.glb") && rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                            rangeRequests.incrementAndGet()
                            val parts = rangeHdr.removePrefix("bytes=").split("-")
                            val start = parts[0].toInt()
                            val end = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: (activePayload.size - 1)
                            val len = (end - start + 1).coerceAtLeast(0)
                            val hdr = (
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Length: $len\r\n" +
                                    "Content-Range: bytes $start-$end/${activePayload.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII)
                            out.write(hdr)
                            out.write(activePayload, start, len)
                            out.flush()
                        } else {
                            val hdr = (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${activePayload.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII)
                            out.write(hdr)
                            out.write(activePayload)
                            out.flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val tempDir = File(System.getProperty("java.io.tmpdir"), "sf_dl_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val port = server.localPort
            val parallelOut = File(tempDir, "out_parallel.glb")
            var lastDone = 0L
            var lastStreams = 0
            val res1 = runBlocking {
                SketchfabClient.downloadFile(
                    url = "http://127.0.0.1:$port/parallel.glb",
                    destFile = parallelOut,
                    expectedSizeBytes = payloadLarge.size.toLong()
                ) { done, _, streams ->
                    lastDone = done
                    lastStreams = streams
                }
            }
            assertTrue("Parallel download should succeed: ${res1.exceptionOrNull()}", res1.isSuccess)
            assertEquals(8, lastStreams)
            assertTrue("Expected probe + 8 chunk requests (>= 9), got ${rangeRequests.get()}", rangeRequests.get() >= 9)
            assertEquals(payloadLarge.size.toLong(), lastDone)
            assertArrayEquals(payloadLarge, parallelOut.readBytes())

            rangeRequests.set(0)
            val medOut = File(tempDir, "out_med.glb")
            var medStreams = 0
            val resMed = runBlocking {
                SketchfabClient.downloadFile(
                    url = "http://127.0.0.1:$port/med.glb",
                    destFile = medOut,
                    expectedSizeBytes = payloadMed.size.toLong()
                ) { _, _, streams ->
                    medStreams = streams
                }
            }
            assertTrue("Medium parallel download should succeed: ${resMed.exceptionOrNull()}", resMed.isSuccess)
            assertEquals(6, medStreams)
            assertTrue("Expected probe + 6 chunk requests (>= 7), got ${rangeRequests.get()}", rangeRequests.get() >= 7)
            assertArrayEquals(payloadMed, medOut.readBytes())

            val fallbackOut = File(tempDir, "out_fallback.glb")
            var fallbackStreams = 0
            val res2 = runBlocking {
                SketchfabClient.downloadFile(
                    url = "http://127.0.0.1:$port/fallback.glb",
                    destFile = fallbackOut,
                    expectedSizeBytes = payloadLarge.size.toLong()
                ) { _, _, streams ->
                    fallbackStreams = streams
                }
            }
            assertTrue("Fallback 200 download should succeed: ${res2.exceptionOrNull()}", res2.isSuccess)
            assertEquals(1, fallbackStreams)
            assertArrayEquals(payloadLarge, fallbackOut.readBytes())
        } finally {
            running.set(false)
            runCatching { server.close() }
            acceptThread.join(1000)
            pool.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
