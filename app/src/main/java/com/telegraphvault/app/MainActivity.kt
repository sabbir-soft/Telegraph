package com.telegraphvault.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.telegraphvault.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var mediaAdapter: MediaGridAdapter
    private lateinit var historyAdapter: HistoryAdapter

    private var currentAlbum: TelegraphAlbum? = null
    private var pendingEnqueueAfterPerm: Triple<String, String, List<MediaItem>>? = null

    private val prefs by lazy { getSharedPreferences("tv_settings_v2", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        pendingEnqueueAfterPerm?.let { (sourceUrl, folder, items) ->
            pendingEnqueueAfterPerm = null
            DownloadService.enqueue(this, sourceUrl, folder, items)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgePadding()
        setupAdapters()
        restoreSettings()
        setupListeners()
        observeQueueState()
        refreshHistoryList()

        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Re-check disk presence so deleted files immediately lose the "Saved" badge
        if (currentAlbum != null) {
            lifecycleScope.launch {
                val map = withContext(Dispatchers.IO) {
                    currentAlbum!!.items.associate { it.url to DownloadLedger.isStillPresentOnDevice(this@MainActivity, it.url) }
                }
                mediaAdapter.refreshSavedFlags { url -> map[url] == true }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun applyEdgeToEdgePadding() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupAdapters() {
        mediaAdapter = MediaGridAdapter { selected, total, unsaved ->
            binding.btnDownloadAll.text = "ডাউনলোড করুন ($selected/$total)"
            binding.btnDownloadAll.isEnabled = selected > 0
            binding.btnToggleSelect.text = if (selected == total) "আনসিলেক্ট" else "সব সিলেক্ট"
            binding.btnSelectUnsaved.visibility =
                if (unsaved in 1 until total) View.VISIBLE else View.GONE
            binding.btnSelectUnsaved.text = "নতুন ($unsaved)"
        }
        binding.rvPreview.layoutManager = GridLayoutManager(this, 3)
        binding.rvPreview.adapter = mediaAdapter
        binding.rvPreview.itemAnimator = null

        historyAdapter = HistoryAdapter { rec ->
            binding.etUrl.setText(rec.sourceUrl)
            fetchTelegraphAlbum(rec.sourceUrl, autoDownload = false)
            binding.rootScroll.smoothScrollTo(0, 0)
        }
        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = historyAdapter
    }

    private fun restoreSettings() {
        binding.switchAutoDownload.isChecked = prefs.getBoolean("auto_download", false)
        binding.switchIncludeVideos.isChecked = prefs.getBoolean("include_videos", true)
    }

    private fun setupListeners() {
        binding.switchAutoDownload.setOnCheckedChangeListener { v, checked ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            prefs.edit().putBoolean("auto_download", checked).apply()
        }

        binding.switchIncludeVideos.setOnCheckedChangeListener { v, checked ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            prefs.edit().putBoolean("include_videos", checked).apply()
        }

        binding.chipBasketStatus.setOnClickListener {
            binding.rootScroll.post {
                val targetY = if (binding.cardQueue.visibility == View.VISIBLE) {
                    binding.cardQueue.top
                } else {
                    binding.cardHistory.top
                }
                binding.rootScroll.smoothScrollTo(0, targetY)
            }
        }

        binding.etFolderName.doAfterTextChanged { text ->
            val safe = TelegraphParser.sanitizeFolderName(text?.toString().orEmpty())
            binding.tvFolderPathPreview.text = "সেভ পাথ: DCIM/Telegraph/$safe"
        }

        binding.btnPaste.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val extracted = TelegraphParser.extractUrl(clipText) ?: clipText.trim()
            if (extracted.isNotBlank()) {
                binding.etUrl.setText(extracted)
                fetchTelegraphAlbum(extracted, autoDownload = false)
            } else {
                Toast.makeText(this, "ক্লিপবোর্ডে কোনো লিংক পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnFetch.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val input = binding.etUrl.text?.toString().orEmpty()
            if (input.isBlank()) {
                Toast.makeText(this, "আগে একটি টেলিগ্রাফ লিংক দিন", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            fetchTelegraphAlbum(input, autoDownload = false)
        }

        binding.btnToggleSelect.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (mediaAdapter.isAllSelected()) {
                mediaAdapter.clearSelection()
            } else {
                mediaAdapter.selectAll()
            }
        }

        binding.btnSelectUnsaved.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            mediaAdapter.selectUnsavedOnly()
        }

        binding.btnDownloadAll.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            val selectedItems = mediaAdapter.getSelectedItems()
            if (selectedItems.isEmpty()) {
                Toast.makeText(this, "কমপক্ষে ১টি ফাইল সিলেক্ট করুন", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val album = currentAlbum ?: return@setOnClickListener
            val folderName = binding.etFolderName.text?.toString()?.trim().orEmpty()
                .ifBlank { album.title }

            enqueueWithPermissions(album.sourceUrl, folderName, selectedItems)
            Toast.makeText(this, "কিউতে যোগ হয়েছে (${selectedItems.size} ফাইল)", Toast.LENGTH_SHORT).show()
        }

        binding.btnCancelCurrent.setOnClickListener {
            DownloadService.cancelCurrent(this)
        }

        binding.btnCancelAll.setOnClickListener {
            DownloadService.cancelAll(this)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val rawIncoming = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }

        val cleanUrl = TelegraphParser.extractUrl(rawIncoming)
        if (!cleanUrl.isNullOrBlank()) {
            binding.etUrl.setText(cleanUrl)
            val autoDownload = prefs.getBoolean("auto_download", false)
            fetchTelegraphAlbum(cleanUrl, autoDownload = autoDownload)
        }
    }

    private fun fetchTelegraphAlbum(rawUrl: String, autoDownload: Boolean) {
        binding.progressFetch.visibility = View.VISIBLE
        binding.btnFetch.isEnabled = false
        binding.tvStatusHint.text = "টেলিগ্রাফ অ্যালবাম স্ক্যান হচ্ছে..."
        binding.tvStatusHint.visibility = View.VISIBLE

        val includeVideos = binding.switchIncludeVideos.isChecked

        lifecycleScope.launch {
            try {
                val album = TelegraphParser.fetchAlbum(this@MainActivity, rawUrl, includeVideos)
                currentAlbum = album

                val safeFolder = TelegraphParser.sanitizeFolderName(album.title)
                val photoCount = album.items.count { it.type == MediaType.IMAGE }
                val videoCount = album.items.count { it.type == MediaType.VIDEO }
                val savedCount = album.items.count { it.isAlreadySaved }

                val summaryParts = mutableListOf<String>()
                if (photoCount > 0) summaryParts.add("$photoCount টি ছবি")
                if (videoCount > 0) summaryParts.add("$videoCount টি ভিডিও")
                if (savedCount > 0) summaryParts.add("$savedCount টি আগেই সেভড")

                binding.etFolderName.setText(safeFolder)
                binding.tvFolderPathPreview.text = "সেভ পাথ: DCIM/Telegraph/$safeFolder"
                binding.tvAlbumSummary.text = summaryParts.joinToString(" • ")
                binding.cardAlbum.visibility = View.VISIBLE
                binding.tvStatusHint.visibility = View.GONE

                mediaAdapter.submitItems(album.items)

                if (autoDownload && album.items.isNotEmpty()) {
                    enqueueWithPermissions(album.sourceUrl, safeFolder, album.items)
                    Toast.makeText(
                        this@MainActivity,
                        "অটো-ডাউনলোড শুরু হয়েছে: $safeFolder",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                binding.tvStatusHint.text = e.localizedMessage ?: "লিংক লোড করা যায়নি।"
                binding.tvStatusHint.visibility = View.VISIBLE
                Toast.makeText(
                    this@MainActivity,
                    e.localizedMessage ?: "লোড করতে সমস্যা হয়েছে",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.progressFetch.visibility = View.GONE
                binding.btnFetch.isEnabled = true
            }
        }
    }

    private fun enqueueWithPermissions(
        sourceUrl: String,
        folderName: String,
        items: List<MediaItem>
    ) {
        val needed = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            pendingEnqueueAfterPerm = Triple(sourceUrl, folderName, items)
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            DownloadService.enqueue(this, sourceUrl, folderName, items)
        }
    }

    private fun observeQueueState() {
        lifecycleScope.launch {
            DownloadQueueStore.state.collectLatest { qState ->
                val active = qState.activeJob
                val queuedCount = qState.queuedJobs.size

                // Update top Basket indicator pill
                when {
                    active != null -> {
                        val extra = if (queuedCount > 0) " (+$queuedCount)" else ""
                        binding.chipBasketStatus.text =
                            "Basket: ${active.processed}/${active.total}$extra"
                        binding.chipBasketStatus.setBackgroundResource(R.drawable.bg_basket_active)
                    }

                    queuedCount > 0 -> {
                        binding.chipBasketStatus.text = "Basket: $queuedCount কিউতে"
                        binding.chipBasketStatus.setBackgroundResource(R.drawable.bg_basket_active)
                    }

                    else -> {
                        binding.chipBasketStatus.text = "Basket: Ready"
                        binding.chipBasketStatus.setBackgroundResource(R.drawable.bg_basket_idle)
                    }
                }

                // Update Live Queue Card
                val latestDone = qState.recentJobs.firstOrNull()
                if (active != null) {
                    binding.cardQueue.visibility = View.VISIBLE
                    binding.btnCancelCurrent.visibility = View.VISIBLE
                    binding.btnCancelAll.visibility = if (queuedCount > 0) View.VISIBLE else View.GONE
                    binding.tvQueueTitle.text = "ডাউনলোড চলছে: ${active.folderName}"
                    binding.tvQueueDetail.text = active.message +
                            if (queuedCount > 0) "\nআরও $queuedCount টি অ্যালবাম কিউতে আছে" else ""
                    binding.progressDownload.max = active.total.coerceAtLeast(1)
                    binding.progressDownload.progress = active.processed
                } else if (latestDone != null) {
                    binding.cardQueue.visibility = View.VISIBLE
                    binding.btnCancelCurrent.visibility = View.GONE
                    binding.btnCancelAll.visibility = View.GONE
                    binding.tvQueueTitle.text = when (latestDone.status) {
                        JobStatus.COMPLETED -> "ডাউনলোড সম্পন্ন: ${latestDone.folderName}"
                        JobStatus.CANCELLED -> "বাতিল: ${latestDone.folderName}"
                        else -> "সমস্যা: ${latestDone.folderName}"
                    }
                    binding.tvQueueDetail.text = latestDone.message
                    binding.progressDownload.max = latestDone.total.coerceAtLeast(1)
                    binding.progressDownload.progress = latestDone.processed

                    refreshHistoryList()
                    if (currentAlbum?.sourceUrl == latestDone.sourceUrl) {
                        val album = currentAlbum!!
                        val savedMap = withContext(Dispatchers.IO) {
                            album.items.associate {
                                it.url to DownloadLedger.isStillPresentOnDevice(this@MainActivity, it.url)
                            }
                        }
                        mediaAdapter.refreshSavedFlags { url -> savedMap[url] == true }
                    }
                } else {
                    binding.cardQueue.visibility = View.GONE
                }
            }
        }
    }

    private fun refreshHistoryList() {
        val list = DownloadLedger.getAlbumHistory(this)
        if (list.isEmpty()) {
            binding.cardHistory.visibility = View.GONE
        } else {
            binding.cardHistory.visibility = View.VISIBLE
            historyAdapter.submitList(list)
        }
    }
}
