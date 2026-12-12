package com.pixelfold.holo3d.sketchfab

data class SketchfabModelSummary(
    val uid: String,
    val name: String,
    val author: String,
    val thumbnailUrl: String?,
    val faceCount: Int,
    val animationCount: Int,
    val isDownloadable: Boolean,
    val licenseLabel: String
) {
    val isAnimated: Boolean get() = animationCount > 0
}

data class SketchfabSearchResult(
    val items: List<SketchfabModelSummary>,
    val nextUrl: String?
)

data class SketchfabDownloadInfo(
    val format: String, // "glb" or "gltf"
    val url: String,
    val sizeBytes: Long
)

data class SketchfabUser(
    val username: String,
    val displayName: String
)
