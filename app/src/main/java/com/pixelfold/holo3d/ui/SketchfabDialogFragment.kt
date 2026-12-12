package com.pixelfold.holo3d.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.pixelfold.holo3d.R
import com.pixelfold.holo3d.databinding.DialogSketchfabBinding
import com.pixelfold.holo3d.library.ModelLibraryRepository
import com.pixelfold.holo3d.library.SavedModelEntry
import com.pixelfold.holo3d.render.AnimatedGltfModel
import com.pixelfold.holo3d.sketchfab.SketchfabClient
import com.pixelfold.holo3d.sketchfab.SketchfabModelSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class SketchfabDialogFragment : DialogFragment() {

    var onModelSelected: ((SavedModelEntry) -> Unit)? = null
    var onPreloadedModelReady: ((SavedModelEntry, AnimatedGltfModel) -> Unit)? = null
    var onLibraryChanged: (() -> Unit)? = null

    private var _binding: DialogSketchfabBinding? = null
    private val binding get() = _binding!!

    private lateinit var repository: ModelLibraryRepository
    private val adapter = ModelListAdapter()

    private var isExploreTab = true
    private var animatedOnly = false
    private var isTokenPanelOpen = false
    private var nextExploreUrl: String? = null

    private val exploreItems = ArrayList<SketchfabModelSummary>()
    private var libraryItems: List<SavedModelEntry> = emptyList()
    private var cachedByUid: Map<String, SavedModelEntry> = emptyMap()
    private val downloadProgress = HashMap<String, Int>()
    private var searchJob: Job? = null
    private var downloadJob: Job? = null
    private var activeDownloadUid: String? = null

    private val thumbCache = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogSketchfabBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.25f)
            val dm = resources.displayMetrics
            val decor = activity?.window?.decorView
            val screenW = if (decor != null && decor.width > 0) decor.width else dm.widthPixels
            val screenH = if (decor != null && decor.height > 0) decor.height else dm.heightPixels
            val isHorizontal = arguments?.getBoolean(ARG_HORIZONTAL_FOLD, true) ?: true
            val ratio = (arguments?.getFloat(ARG_FOLD_RATIO, 0.5f) ?: 0.5f).coerceIn(0.35f, 0.65f)

            if (isHorizontal) {
                val upperHalfPx = (screenH * ratio).toInt()
                val topMarginPx = (8 * dm.density).toInt()
                val creaseMarginPx = (14 * dm.density).toInt()
                val dialogH = (upperHalfPx - topMarginPx - creaseMarginPx)
                    .coerceAtLeast((240 * dm.density).toInt())
                val dialogW = (540 * dm.density).toInt().coerceAtMost((screenW * 0.94f).toInt())
                setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                attributes = attributes.apply { y = topMarginPx }
                setLayout(dialogW, dialogH)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            } else {
                val rightHalfPx = (screenW * (1f - ratio)).toInt()
                val dialogW = (rightHalfPx - (20 * dm.density).toInt())
                    .coerceAtLeast((260 * dm.density).toInt())
                val dialogH = (screenH * 0.88f).toInt()
                setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
                attributes = attributes.apply { x = (8 * dm.density).toInt() }
                setLayout(dialogW, dialogH)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        repository = ModelLibraryRepository(requireContext())

        binding.recyclerModels.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerModels.adapter = adapter

        refreshTokenUi()
        refreshLibraryList()

        binding.btnClose.setOnClickListener { dismiss() }

        binding.btnTokenToggle.setOnClickListener {
            isTokenPanelOpen = !isTokenPanelOpen
            binding.tokenPanel.visibility = if (isTokenPanelOpen) View.VISIBLE else View.GONE
            if (isTokenPanelOpen && binding.editToken.text.isNullOrBlank()) {
                binding.editToken.setText(loadSavedToken())
            }
        }

        binding.btnClearToken.setOnClickListener {
            saveToken("", "")
            binding.editToken.setText("")
            refreshTokenUi()
            Toast.makeText(requireContext(), "已清除 Sketchfab Token", Toast.LENGTH_SHORT).show()
        }

        binding.btnVerifyToken.setOnClickListener {
            val token = binding.editToken.text?.toString()?.trim().orEmpty()
            if (token.isEmpty()) {
                Toast.makeText(requireContext(), "请先粘贴 Token", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.progressLoading.visibility = View.VISIBLE
            binding.txtStatus.text = "正在验证 Sketchfab Token..."
            viewLifecycleOwner.lifecycleScope.launch {
                val res = SketchfabClient.verifyToken(token)
                binding.progressLoading.visibility = View.GONE
                res.onSuccess { user ->
                    saveToken(token, user.displayName)
                    refreshTokenUi()
                    isTokenPanelOpen = false
                    binding.tokenPanel.visibility = View.GONE
                    binding.txtStatus.text = "已登录 @${user.displayName}，点击任意模型即可下载"
                }.onFailure { err ->
                    binding.txtStatus.text = err.message ?: "Token 验证失败"
                    Toast.makeText(requireContext(), binding.txtStatus.text, Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.tabExplore.setOnClickListener { switchTab(explore = true) }
        binding.tabLibrary.setOnClickListener { switchTab(explore = false) }

        binding.btnFilterAnimated.setOnClickListener {
            animatedOnly = !animatedOnly
            applyChipStyle(binding.btnFilterAnimated, animatedOnly)
            if (isExploreTab) {
                runSearchOrLookup(binding.editSearch.text?.toString().orEmpty())
            } else {
                submitCurrentList()
            }
        }

        binding.btnSearch.setOnClickListener {
            runSearchOrLookup(binding.editSearch.text?.toString().orEmpty())
        }
        binding.editSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearchOrLookup(binding.editSearch.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }

        binding.btnLoadMore.setOnClickListener {
            val next = nextExploreUrl ?: return@setOnClickListener
            loadMoreExplore(next)
        }

        // Load popular downloadable models right away (no token needed for public browse)
        runSearchOrLookup("")
    }

    override fun onDestroyView() {
        searchJob?.cancel()
        downloadJob?.cancel()
        _binding = null
        super.onDestroyView()
    }

    private fun switchTab(explore: Boolean) {
        isExploreTab = explore
        applyChipStyle(binding.tabExplore, explore)
        applyChipStyle(binding.tabLibrary, !explore)
        binding.searchRow.visibility = if (explore) View.VISIBLE else View.GONE
        binding.btnLoadMore.visibility = if (explore && nextExploreUrl != null) View.VISIBLE else View.GONE
        if (!explore) {
            refreshLibraryList()
            binding.txtStatus.text = if (libraryItems.isEmpty()) {
                "本地模型库暂无缓存模型，可在探索页下载或从主界面 + 3D 导入"
            } else {
                "点击即可离线打开到全息舞台"
            }
        } else {
            binding.txtStatus.text = "支持搜索关键词或直接粘贴 Sketchfab 模型链接"
        }
        submitCurrentList()
    }

    private fun refreshLibraryList() {
        libraryItems = repository.listEntries()
        cachedByUid = libraryItems.mapNotNull { entry ->
            entry.sourceUid?.lowercase()?.let { uid -> uid to entry }
        }.toMap()
        if (_binding != null) {
            binding.tabLibrary.text = "本地模型库 (${libraryItems.size})"
        }
    }

    private fun runSearchOrLookup(rawInput: String) {
        if (!isExploreTab) switchTab(explore = true)
        searchJob?.cancel()
        val uid = SketchfabClient.extractModelUid(rawInput)
        binding.progressLoading.visibility = View.VISIBLE
        binding.btnLoadMore.visibility = View.GONE

        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            if (uid != null) {
                binding.txtStatus.text = "正在解析链接模型 $uid..."
                val res = SketchfabClient.fetchModelSummary(uid)
                binding.progressLoading.visibility = View.GONE
                res.onSuccess { summary ->
                    exploreItems.clear()
                    exploreItems.add(summary)
                    nextExploreUrl = null
                    binding.txtStatus.text = if (summary.isDownloadable) {
                        "已解析模型「${summary.name}」"
                    } else {
                        "该模型作者未开放下载 (${summary.name})"
                    }
                    submitCurrentList()
                }.onFailure { err ->
                    binding.txtStatus.text = err.message ?: "模型解析失败"
                }
            } else {
                val query = rawInput.trim()
                binding.txtStatus.text = if (query.isEmpty()) "正在加载 Sketchfab 热门可下载模型..." else "正在搜索「$query」..."
                val res = SketchfabClient.searchModels(query = query, animatedOnly = animatedOnly)
                binding.progressLoading.visibility = View.GONE
                res.onSuccess { page ->
                    exploreItems.clear()
                    exploreItems.addAll(page.items)
                    nextExploreUrl = page.nextUrl
                    binding.btnLoadMore.visibility = if (nextExploreUrl != null) View.VISIBLE else View.GONE
                    binding.txtStatus.text = if (page.items.isEmpty()) {
                        "未找到匹配的可下载模型，换个关键词试试"
                    } else {
                        "找到 ${page.items.size} 个模型（公开搜索免 Token，下载需验证一次 Token）"
                    }
                    submitCurrentList()
                }.onFailure { err ->
                    binding.txtStatus.text = err.message ?: "搜索失败，请检查网络连接"
                }
            }
        }
    }

    private fun loadMoreExplore(nextUrl: String) {
        if (searchJob?.isActive == true) return
        binding.progressLoading.visibility = View.VISIBLE
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            val res = SketchfabClient.searchModels(query = "", animatedOnly = animatedOnly, nextUrl = nextUrl)
            binding.progressLoading.visibility = View.GONE
            res.onSuccess { page ->
                exploreItems.addAll(page.items)
                nextExploreUrl = page.nextUrl
                binding.btnLoadMore.visibility = if (nextExploreUrl != null) View.VISIBLE else View.GONE
                submitCurrentList()
            }.onFailure { err ->
                Toast.makeText(requireContext(), err.message ?: "加载更多失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun submitCurrentList() {
        val rows: List<RowItem> = if (isExploreTab) {
            exploreItems
                .filter { !animatedOnly || it.isAnimated }
                .map { summary ->
                    val cached = cachedByUid[summary.uid.lowercase()]
                    RowItem.Remote(summary, cached, downloadProgress[summary.uid])
                }
        } else {
            libraryItems
                .filter { !animatedOnly || it.isAnimated }
                .map { entry -> RowItem.Local(entry) }
        }
        adapter.submit(rows)
    }

    private fun handleDownloadModel(summary: SketchfabModelSummary) {
        if (!summary.isDownloadable) {
            Toast.makeText(requireContext(), "该模型作者未开放下载", Toast.LENGTH_SHORT).show()
            return
        }
        if (activeDownloadUid == summary.uid) {
            downloadJob?.cancel()
            downloadJob = null
            activeDownloadUid = null
            downloadProgress.remove(summary.uid)
            submitCurrentList()
            binding.txtStatus.text = "已取消下载「${summary.name}」"
            return
        }
        val cached = cachedByUid[summary.uid.lowercase()]
        if (cached != null) {
            onModelSelected?.invoke(cached)
            dismiss()
            return
        }

        val token = loadSavedToken()
        if (token.isBlank()) {
            isTokenPanelOpen = true
            binding.tokenPanel.visibility = View.VISIBLE
            Toast.makeText(requireContext(), "请先填写并保存你的 Sketchfab API Token", Toast.LENGTH_LONG).show()
            return
        }

        if (activeDownloadUid != null) {
            Toast.makeText(requireContext(), "已有模型正在下载中，请稍候", Toast.LENGTH_SHORT).show()
            return
        }

        activeDownloadUid = summary.uid
        downloadProgress[summary.uid] = 0
        submitCurrentList()
        binding.txtStatus.text = "正在获取「${summary.name}」下载链接..."

        downloadJob = viewLifecycleOwner.lifecycleScope.launch {
            val tmpFile = File(requireContext().cacheDir, "sf_dl_${summary.uid}.tmp")
            val thumbDeferred = async(Dispatchers.IO) {
                summary.thumbnailUrl?.let { SketchfabClient.downloadBytes(it) }
            }
            try {
                val infoRes = SketchfabClient.requestDownloadInfo(summary.uid, token)
                val info = infoRes.getOrElse { err ->
                    thumbDeferred.cancel()
                    activeDownloadUid = null
                    downloadProgress.remove(summary.uid)
                    submitCurrentList()
                    val msg = err.message ?: "获取下载链接失败"
                    binding.txtStatus.text = msg
                    Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
                    if (msg.contains("Token", ignoreCase = true)) {
                        isTokenPanelOpen = true
                        binding.tokenPanel.visibility = View.VISIBLE
                    }
                    return@launch
                }

                val sizeText = if (info.sizeBytes > 0) " (${formatBytes(info.sizeBytes)})" else ""
                binding.txtStatus.text = "正在探测并加速下载「${summary.name}」$sizeText..."
                val dlStartNs = System.nanoTime()
                val lastUiMs = AtomicLong(0L)
                val speedLock = Any()
                var lastSampleNs = dlStartNs
                var lastSampleBytes = 0L
                var emaBps = 0.0
                var loggedMode = false

                val dlRes = SketchfabClient.downloadFile(info.url, tmpFile, info.sizeBytes) { done, total, streams ->
                    val expected = if (total > 0) total else info.sizeBytes
                    val pct = if (expected > 0) ((done * 100L) / expected).toInt().coerceIn(0, 99) else 35
                    if (!loggedMode) {
                        loggedMode = true
                        Log.d("Sketchfab", "Download start uid=${summary.uid} streams=$streams expected=$expected fmt=${info.format}")
                    }
                    val nowMs = System.currentTimeMillis()
                    val prevMs = lastUiMs.get()
                    if (nowMs - prevMs < 150L && done > 0L && done < expected) return@downloadFile
                    if (done > 0L && done < expected && !lastUiMs.compareAndSet(prevMs, nowMs)) return@downloadFile

                    val nowNs = System.nanoTime()
                    val instBps: Double
                    synchronized(speedLock) {
                        val dtSec = ((nowNs - lastSampleNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val deltaBytes = (done - lastSampleBytes).coerceAtLeast(0L)
                        val recentBps = deltaBytes / dtSec
                        if (done > 0L) {
                            emaBps = if (emaBps <= 0.0) recentBps else (emaBps * 0.45 + recentBps * 0.55)
                            lastSampleNs = nowNs
                            lastSampleBytes = done
                        }
                        instBps = emaBps
                    }
                    val totalPart = if (expected > 0) " / ${formatBytes(expected)}" else ""
                    val modeTag = if (streams > 1) "${streams}线程" else "单线程"
                    val speedText = if (instBps > 0.0) "${formatBytes(instBps.toLong())}/s" else "连接中"
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) progressUi@{
                        if (_binding == null || activeDownloadUid != summary.uid) return@progressUi
                        downloadProgress[summary.uid] = pct
                        adapter.updateDownloadProgress(summary.uid, pct)
                        binding.txtStatus.text = "$modeTag $pct% • ${formatBytes(done)}$totalPart • $speedText（点进度取消）"
                    }
                }
                val totalSec = ((System.nanoTime() - dlStartNs) / 1_000_000_000.0).coerceAtLeast(0.01)
                Log.d("Sketchfab", "Download finished uid=${summary.uid} elapsed=${String.format(Locale.US, "%.2fs", totalSec)} bytes=${tmpFile.length()}")

                dlRes.onFailure { err ->
                    if (err is CancellationException) throw err
                    thumbDeferred.cancel()
                    tmpFile.delete()
                    activeDownloadUid = null
                    downloadProgress.remove(summary.uid)
                    submitCurrentList()
                    val msg = err.message ?: "下载失败"
                    binding.txtStatus.text = msg
                    Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
                    return@launch
                }

                binding.txtStatus.text = "正在解析并加载到全息舞台..."
                val thumbBytes = thumbDeferred.await()
                val saveRes = withContext(Dispatchers.IO) {
                    try {
                        repository.saveSketchfabModelAndLoad(summary, info.format, tmpFile, thumbBytes)
                    } finally {
                        tmpFile.delete()
                    }
                }

                activeDownloadUid = null
                downloadProgress.remove(summary.uid)
                saveRes.onSuccess { bundle ->
                    refreshLibraryList()
                    onLibraryChanged?.invoke()
                    val preloadedHandler = onPreloadedModelReady
                    if (preloadedHandler != null) {
                        preloadedHandler.invoke(bundle.entry, bundle.loadedModel)
                    } else {
                        bundle.loadedModel.recycleBitmaps()
                        onModelSelected?.invoke(bundle.entry)
                    }
                    dismiss()
                }.onFailure { err ->
                    submitCurrentList()
                    val msg = err.message ?: "模型保存或解析失败"
                    binding.txtStatus.text = msg
                    Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
                }
            } catch (ce: CancellationException) {
                thumbDeferred.cancel()
                tmpFile.delete()
                throw ce
            }
        }
    }

    private fun handleDeleteEntry(entry: SavedModelEntry) {
        repository.deleteEntry(entry.id)
        refreshLibraryList()
        onLibraryChanged?.invoke()
        submitCurrentList()
        Toast.makeText(requireContext(), "已删除「${entry.name}」", Toast.LENGTH_SHORT).show()
    }

    private fun loadSavedToken(): String {
        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
    }

    private fun saveToken(token: String, displayName: String) {
        requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_USER, displayName)
            .apply()
    }

    private fun refreshTokenUi() {
        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasToken = !prefs.getString(KEY_TOKEN, "").isNullOrBlank()
        val user = prefs.getString(KEY_USER, "").orEmpty()
        if (hasToken) {
            binding.btnTokenToggle.text = if (user.isNotBlank()) "@$user" else "Token 已保存"
            binding.btnTokenToggle.setTextColor(0xFF00E676.toInt())
        } else {
            binding.btnTokenToggle.text = "Token 未配置"
            binding.btnTokenToggle.setTextColor(0xFF7FD8FF.toInt())
        }
    }

    private fun applyChipStyle(view: TextView, active: Boolean) {
        view.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip_idle)
        view.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFFB8C8DF.toInt())
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }
    }

    private fun bindThumbnail(img: ImageView, url: String?, localFile: File?) {
        val tagKey = localFile?.absolutePath ?: url.orEmpty()
        img.tag = tagKey
        if (tagKey.isEmpty()) {
            img.setImageDrawable(null)
            return
        }
        thumbCache.get(tagKey)?.let { cached ->
            img.setImageBitmap(cached)
            return
        }
        img.setImageDrawable(null)
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val bmp = try {
                if (localFile != null && localFile.isFile) {
                    BitmapFactory.decodeFile(localFile.absolutePath)
                } else if (url != null) {
                    val bytes = SketchfabClient.downloadBytes(url, maxBytes = 1024 * 1024)
                    bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                thumbCache.put(tagKey, bmp)
                withContext(Dispatchers.Main) {
                    if (img.tag == tagKey && _binding != null) {
                        img.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private sealed class RowItem {
        data class Remote(
            val summary: SketchfabModelSummary,
            val cached: SavedModelEntry?,
            val progressPct: Int?
        ) : RowItem()

        data class Local(val entry: SavedModelEntry) : RowItem()
    }

    private inner class ModelListAdapter : RecyclerView.Adapter<ModelViewHolder>() {
        private val items = ArrayList<RowItem>()

        fun submit(newItems: List<RowItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        fun updateDownloadProgress(uid: String, pct: Int) {
            val idx = items.indexOfFirst { it is RowItem.Remote && it.summary.uid == uid }
            if (idx >= 0) {
                val old = items[idx] as RowItem.Remote
                items[idx] = old.copy(progressPct = pct)
                notifyItemChanged(idx, PAYLOAD_PROGRESS)
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ModelViewHolder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_sketchfab_model, parent, false)
            return ModelViewHolder(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ModelViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun onBindViewHolder(holder: ModelViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.contains(PAYLOAD_PROGRESS)) {
                val item = items[position]
                if (item is RowItem.Remote) {
                    holder.bindProgressOnly(item.progressPct)
                    return
                }
            }
            holder.bind(items[position])
        }
    }

    private inner class ModelViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val imgThumb: ImageView = view.findViewById(R.id.imgThumb)
        private val txtName: TextView = view.findViewById(R.id.txtName)
        private val badgeAnimated: TextView = view.findViewById(R.id.badgeAnimated)
        private val txtMeta: TextView = view.findViewById(R.id.txtMeta)
        private val txtFormat: TextView = view.findViewById(R.id.txtFormat)
        private val btnAction: TextView = view.findViewById(R.id.btnAction)
        private val btnDelete: TextView = view.findViewById(R.id.btnDelete)
        private val itemProgress: ProgressBar = view.findViewById(R.id.itemProgress)

        fun bindProgressOnly(progressPct: Int?) {
            if (progressPct != null) {
                itemProgress.visibility = View.VISIBLE
                itemProgress.progress = progressPct
                btnAction.text = "${progressPct}%"
                btnAction.setBackgroundResource(R.drawable.bg_chip_idle)
                btnDelete.visibility = View.GONE
            }
        }

        fun bind(row: RowItem) {
            when (row) {
                is RowItem.Remote -> {
                    val s = row.summary
                    txtName.text = s.name
                    badgeAnimated.visibility = if (s.isAnimated) View.VISIBLE else View.GONE
                    val faces = if (s.faceCount > 0) "${(s.faceCount / 1000).coerceAtLeast(1)}k 面" else ""
                    txtMeta.text = listOf(s.author, faces, s.licenseLabel).filter { it.isNotEmpty() }.joinToString(" • ")
                    txtFormat.text = when {
                        row.cached != null -> "已离线缓存 (${row.cached.format.uppercase(Locale.US)})"
                        s.isDownloadable -> "可下载 glTF/GLB"
                        else -> "未开放下载"
                    }
                    bindThumbnail(imgThumb, s.thumbnailUrl, row.cached?.let { repository.resolveThumbnailFile(it) })

                    if (row.progressPct != null) {
                        itemProgress.visibility = View.VISIBLE
                        itemProgress.progress = row.progressPct
                        btnAction.text = "${row.progressPct}%"
                        btnAction.setBackgroundResource(R.drawable.bg_chip_idle)
                    } else {
                        itemProgress.visibility = View.GONE
                        btnAction.text = if (row.cached != null) "打开" else if (s.isDownloadable) "下载" else "不可用"
                        btnAction.setBackgroundResource(
                            if (row.cached != null || s.isDownloadable) R.drawable.bg_chip_active else R.drawable.bg_chip_idle
                        )
                    }
                    btnDelete.visibility = if (row.cached != null && row.progressPct == null) View.VISIBLE else View.GONE
                    btnAction.setOnClickListener { handleDownloadModel(s) }
                    btnDelete.setOnClickListener {
                        row.cached?.let { handleDeleteEntry(it) }
                    }
                }

                is RowItem.Local -> {
                    val e = row.entry
                    txtName.text = e.name
                    badgeAnimated.visibility = if (e.isAnimated) View.VISIBLE else View.GONE
                    val srcLabel = if (e.source == "sketchfab") "Sketchfab" else "本地导入"
                    txtMeta.text = "$srcLabel • ${formatBytes(e.sizeBytes)}"
                    txtFormat.text = "离线可用 (${e.format.uppercase(Locale.US)})"
                    bindThumbnail(imgThumb, null, repository.resolveThumbnailFile(e))

                    itemProgress.visibility = View.GONE
                    btnAction.text = "打开"
                    btnAction.setBackgroundResource(R.drawable.bg_chip_active)
                    btnDelete.visibility = View.VISIBLE
                    btnAction.setOnClickListener {
                        onModelSelected?.invoke(e)
                        dismiss()
                    }
                    btnDelete.setOnClickListener { handleDeleteEntry(e) }
                }
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "sketchfab_prefs"
        private const val KEY_TOKEN = "api_token"
        private const val KEY_USER = "display_user"
        private const val ARG_HORIZONTAL_FOLD = "arg_horizontal_fold"
        private const val ARG_FOLD_RATIO = "arg_fold_ratio"
        private const val PAYLOAD_PROGRESS = "payload_progress"

        fun newInstance(isHorizontalFold: Boolean, foldRatio: Float): SketchfabDialogFragment {
            return SketchfabDialogFragment().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_HORIZONTAL_FOLD, isHorizontalFold)
                    putFloat(ARG_FOLD_RATIO, foldRatio)
                }
            }
        }
    }
}
