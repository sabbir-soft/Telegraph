package com.telegraphvault.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class DownloadService : Service() {

    private data class QueuedJobPayload(
        val id: String,
        val sourceUrl: String,
        val folderName: String,
        val urls: List<String>,
        val types: List<String>
    )

    companion object {
        const val ACTION_ENQUEUE = "com.telegraphvault.app.ACTION_ENQUEUE"
        const val ACTION_CANCEL_CURRENT = "com.telegraphvault.app.ACTION_CANCEL_CURRENT"
        const val ACTION_CANCEL_ALL = "com.telegraphvault.app.ACTION_CANCEL_ALL"

        const val EXTRA_SOURCE_URL = "extra_source_url"
        const val EXTRA_FOLDER_NAME = "extra_folder_name"
        const val EXTRA_URLS = "extra_urls"
        const val EXTRA_TYPES = "extra_types"

        private const val CHANNEL_PROGRESS_ID = "tv_download_progress"
        private const val CHANNEL_DONE_ID = "tv_download_done"
        private const val NOTIF_PROGRESS_ID = 2001
        private const val NOTIF_DONE_BASE_ID = 3000

        // 8-worker high-speed parallel engine
        private const val PARALLEL_WORKERS = 8

        fun enqueue(
            context: Context,
            sourceUrl: String,
            folderName: String,
            items: List<MediaItem>
        ) {
            if (items.isEmpty()) return
            val urls = ArrayList<String>(items.size)
            val types = ArrayList<String>(items.size)
            for (item in items) {
                urls.add(item.url)
                types.add(item.type.name)
            }
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_SOURCE_URL, sourceUrl)
                putExtra(EXTRA_FOLDER_NAME, folderName)
                putStringArrayListExtra(EXTRA_URLS, urls)
                putStringArrayListExtra(EXTRA_TYPES, types)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancelCurrent(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL_CURRENT
            }
            context.startService(intent)
        }

        fun cancelAll(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL_ALL
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobChannel = Channel<QueuedJobPayload>(Channel.UNLIMITED)
    private var consumerStarted = false
    private var currentBatchJob: Job? = null
    private lateinit var notifManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val doneNotifSeq = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannels()
        startQueueConsumer()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_CURRENT -> {
                currentBatchJob?.cancel()
            }

            ACTION_CANCEL_ALL -> {
                drainPendingChannel()
                DownloadQueueStore.clearPendingQueue()
                currentBatchJob?.cancel()
            }

            ACTION_ENQUEUE -> {
                val sourceUrl = intent.getStringExtra(EXTRA_SOURCE_URL).orEmpty()
                val rawFolder = intent.getStringExtra(EXTRA_FOLDER_NAME).orEmpty()
                val folderName = TelegraphParser.sanitizeFolderName(rawFolder)
                val urls = intent.getStringArrayListExtra(EXTRA_URLS) ?: arrayListOf()
                val types = intent.getStringArrayListExtra(EXTRA_TYPES) ?: arrayListOf()

                if (urls.isEmpty()) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }

                val jobId = UUID.randomUUID().toString()
                val displayPath = "DCIM/Telegraph/$folderName"

                DownloadQueueStore.enqueue(
                    DownloadJobState(
                        id = jobId,
                        sourceUrl = sourceUrl,
                        folderName = folderName,
                        displayPath = displayPath,
                        total = urls.size,
                        status = JobStatus.QUEUED,
                        message = "কিউতে যোগ হয়েছে (${urls.size} ফাইল)"
                    )
                )

                startForegroundSafe(
                    buildProgressNotification(
                        title = "TelegraphVault প্রসেস করছে...",
                        subtitle = "$folderName (${urls.size} ফাইল কিউতে)",
                        done = 0,
                        total = urls.size
                    )
                )

                jobChannel.trySend(
                    QueuedJobPayload(
                        id = jobId,
                        sourceUrl = sourceUrl,
                        folderName = folderName,
                        urls = urls,
                        types = types
                    )
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun startQueueConsumer() {
        if (consumerStarted) return
        consumerStarted = true

        serviceScope.launch {
            for (payload in jobChannel) {
                acquireWakeLock()
                try {
                    DownloadQueueStore.promoteToActive(payload.id)
                    val job = launch {
                        executeAlbumDownload(payload)
                    }
                    currentBatchJob = job
                    job.join()
                } finally {
                    currentBatchJob = null
                    releaseWakeLock()
                    if (DownloadQueueStore.state.value.queuedJobs.isEmpty()) {
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
            }
        }
    }

    private suspend fun executeAlbumDownload(payload: QueuedJobPayload) {
        val total = payload.urls.size
        val displayPath = "DCIM/Telegraph/${payload.folderName}"
        val downloadedCount = AtomicInteger(0)
        val skippedCount = AtomicInteger(0)
        val failedCount = AtomicInteger(0)
        val semaphore = Semaphore(PARALLEL_WORKERS)
        val padWidth = total.toString().length.coerceAtLeast(3)
        var lastNotifMs = 0L

        DownloadQueueStore.updateActive {
            it.copy(
                status = JobStatus.DOWNLOADING,
                message = "৮টি ওয়ার্কারে হাই-কোয়ালিটি ডাউনলোড চলছে..."
            )
        }

        try {
            coroutineScope {
                val tasks = payload.urls.mapIndexed { idx, url ->
                    async {
                        semaphore.withPermit {
                            val type = payload.types.getOrNull(idx)?.let {
                                runCatching { MediaType.valueOf(it) }.getOrDefault(MediaType.IMAGE)
                            } ?: MediaType.IMAGE

                            if (DownloadLedger.isStillPresentOnDevice(applicationContext, url)) {
                                skippedCount.incrementAndGet()
                            } else {
                                val fileBase = (idx + 1).toString().padStart(padWidth, '0')
                                val ok = downloadSingleWithRetry(url, type, payload.folderName, fileBase)
                                if (ok) {
                                    downloadedCount.incrementAndGet()
                                } else {
                                    failedCount.incrementAndGet()
                                }
                            }

                            val dl = downloadedCount.get()
                            val sk = skippedCount.get()
                            val fl = failedCount.get()
                            val processed = dl + sk + fl

                            val msgParts = mutableListOf<String>()
                            msgParts.add("$processed / $total")
                            if (sk > 0) msgParts.add("আগেই সেভড: $sk")
                            if (fl > 0) msgParts.add("ব্যর্থ: $fl")

                            DownloadQueueStore.updateActive { cur ->
                                cur.copy(
                                    downloaded = dl,
                                    skippedExisting = sk,
                                    failed = fl,
                                    message = msgParts.joinToString(" • ")
                                )
                            }

                            val now = System.currentTimeMillis()
                            if (now - lastNotifMs > 300L || processed == total) {
                                lastNotifMs = now
                                val queuedExtra = DownloadQueueStore.state.value.queuedJobs.size
                                val suffix = if (queuedExtra > 0) " (+$queuedExtra কিউতে)" else ""
                                notifManager.notify(
                                    NOTIF_PROGRESS_ID,
                                    buildProgressNotification(
                                        title = "${payload.folderName}$suffix",
                                        subtitle = msgParts.joinToString(" • "),
                                        done = processed,
                                        total = total
                                    )
                                )
                            }
                        }
                    }
                }
                tasks.awaitAll()
            }

            val dl = downloadedCount.get()
            val sk = skippedCount.get()
            val fl = failedCount.get()
            val totalSaved = dl + sk

            DownloadLedger.recordAlbumHistory(
                context = applicationContext,
                sourceUrl = payload.sourceUrl,
                folderName = payload.folderName,
                totalItems = total,
                savedCount = totalSaved
            )

            val summary = buildString {
                if (fl == 0) {
                    append("সম্পন্ন! ")
                    if (dl > 0) append("$dl টি নতুন সেভ হয়েছে")
                    if (sk > 0) {
                        if (dl > 0) append(", ")
                        append("$sk টি আগেই ছিল")
                    }
                } else {
                    append("$totalSaved/$total টি সেভ হয়েছে ($fl টি ব্যর্থ)")
                }
                append("\nফোল্ডার: $displayPath")
            }

            val finalJob = DownloadJobState(
                id = payload.id,
                sourceUrl = payload.sourceUrl,
                folderName = payload.folderName,
                displayPath = displayPath,
                total = total,
                downloaded = dl,
                skippedExisting = sk,
                failed = fl,
                status = if (totalSaved > 0 || fl == 0) JobStatus.COMPLETED else JobStatus.ERROR,
                message = summary
            )
            DownloadQueueStore.finishActive(finalJob)
            postDoneNotification(payload.folderName, totalSaved, total, displayPath)
        } catch (_: CancellationException) {
            val dl = downloadedCount.get()
            val sk = skippedCount.get()
            val fl = failedCount.get()
            val cancelledJob = DownloadJobState(
                id = payload.id,
                sourceUrl = payload.sourceUrl,
                folderName = payload.folderName,
                displayPath = displayPath,
                total = total,
                downloaded = dl,
                skippedExisting = sk,
                failed = fl,
                status = JobStatus.CANCELLED,
                message = "বাতিল করা হয়েছে (${dl + sk}/$total সেভ হয়েছে)"
            )
            DownloadQueueStore.finishActive(cancelledJob)
        } catch (e: Exception) {
            val errJob = DownloadJobState(
                id = payload.id,
                sourceUrl = payload.sourceUrl,
                folderName = payload.folderName,
                displayPath = displayPath,
                total = total,
                downloaded = downloadedCount.get(),
                skippedExisting = skippedCount.get(),
                failed = failedCount.get(),
                status = JobStatus.ERROR,
                message = "ত্রুটি: ${e.localizedMessage ?: "অজানা সমস্যা"}"
            )
            DownloadQueueStore.finishActive(errJob)
        }
    }

    private suspend fun downloadSingleWithRetry(
        url: String,
        mediaType: MediaType,
        folderName: String,
        fileBaseName: String
    ): Boolean {
        repeat(3) { attempt ->
            try {
                if (downloadAndSave(url, mediaType, folderName, fileBaseName)) {
                    return true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Retry with backoff
            }
            if (attempt < 2) {
                delay(650L * (attempt + 1))
            }
        }
        return false
    }

    private fun downloadAndSave(
        url: String,
        hintType: MediaType,
        folderName: String,
        fileBaseName: String
    ): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", TelegraphParser.USER_AGENT)
            .header("Referer", "https://telegra.ph/")
            .build()

        TelegraphParser.httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return false
            val body = response.body ?: return false
            val contentType = response.header("Content-Type")?.lowercase(Locale.US).orEmpty()
            val (ext, mime, resolvedType) = detectMediaFormat(contentType, url, hintType)
            val fileName = "$fileBaseName.$ext"

            val savedRef = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(body.byteStream(), folderName, fileName, mime, resolvedType)
            } else {
                saveLegacyStorage(body.byteStream(), folderName, fileName, mime)
            }

            if (savedRef != null) {
                DownloadLedger.recordSavedFile(applicationContext, url, savedRef)
                return true
            }
            return false
        }
    }

    private fun saveViaMediaStore(
        inputStream: InputStream,
        folderName: String,
        fileName: String,
        mimeType: String,
        mediaType: MediaType
    ): String? {
        val resolver = applicationContext.contentResolver
        // DCIM is officially permitted by Android 10-16 for BOTH Images and Videos,
        // so mixed albums stay cleanly together in the exact same Gallery album folder.
        val relativePath = "${Environment.DIRECTORY_DCIM}/Telegraph/$folderName"

        val collectionUri = if (mediaType == MediaType.VIDEO) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collectionUri, values) ?: return null

        return try {
            var bytesWritten = 0L
            resolver.openOutputStream(uri)?.use { out ->
                bytesWritten = inputStream.copyTo(out, bufferSize = 32 * 1024)
            } ?: run {
                resolver.delete(uri, null, null)
                return null
            }

            if (bytesWritten <= 0L) {
                resolver.delete(uri, null, null)
                return null
            }

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            uri.toString()
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacyStorage(
        inputStream: InputStream,
        folderName: String,
        fileName: String,
        mimeType: String
    ): String? {
        val dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val albumDir = File(File(dcimDir, "Telegraph"), folderName)
        if (!albumDir.exists() && !albumDir.mkdirs()) return null

        val outFile = File(albumDir, fileName)
        var bytesWritten = 0L
        FileOutputStream(outFile).use { out ->
            bytesWritten = inputStream.copyTo(out, bufferSize = 32 * 1024)
        }
        if (bytesWritten <= 0L) {
            outFile.delete()
            return null
        }
        MediaScannerConnection.scanFile(
            applicationContext,
            arrayOf(outFile.absolutePath),
            arrayOf(mimeType),
            null
        )
        return outFile.absolutePath
    }

    private fun detectMediaFormat(
        contentType: String,
        url: String,
        hint: MediaType
    ): Triple<String, String, MediaType> {
        val lowerUrl = url.substringBefore('?').lowercase(Locale.US)
        return when {
            contentType.contains("mp4") || lowerUrl.endsWith(".mp4") ->
                Triple("mp4", "video/mp4", MediaType.VIDEO)

            contentType.contains("webm") || lowerUrl.endsWith(".webm") ->
                Triple("webm", "video/webm", MediaType.VIDEO)

            contentType.contains("png") || lowerUrl.endsWith(".png") ->
                Triple("png", "image/png", MediaType.IMAGE)

            contentType.contains("webp") || lowerUrl.endsWith(".webp") ->
                Triple("webp", "image/webp", MediaType.IMAGE)

            contentType.contains("gif") || lowerUrl.endsWith(".gif") ->
                Triple("gif", "image/gif", MediaType.IMAGE)

            hint == MediaType.VIDEO ->
                Triple("mp4", "video/mp4", MediaType.VIDEO)

            else ->
                Triple("jpg", "image/jpeg", MediaType.IMAGE)
        }
    }

    private fun drainPendingChannel() {
        while (jobChannel.tryReceive().isSuccess) {
            // discard queued items
        }
    }

    private fun stopIfIdle() {
        if (DownloadQueueStore.state.value.activeJob == null &&
            DownloadQueueStore.state.value.queuedJobs.isEmpty()
        ) {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TelegraphVault::BatchDL")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(15 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun startForegroundSafe(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_PROGRESS_ID, notification, type)
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun buildProgressNotification(
        title: String,
        subtitle: String,
        done: Int,
        total: Int
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).apply { action = ACTION_CANCEL_CURRENT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(total.coerceAtLeast(1), done.coerceAtMost(total.coerceAtLeast(1)), false)
            .setContentIntent(openIntent)
            .addAction(0, "বাতিল", cancelIntent)
            .build()
    }

    private fun postDoneNotification(folderName: String, saved: Int, total: Int, path: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_DONE_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("সেভ সম্পন্ন: $folderName")
            .setContentText("$saved/$total ফাইল সেভ হয়েছে ($path)")
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()

        notifManager.notify(NOTIF_DONE_BASE_ID + (doneNotifSeq.incrementAndGet() % 50), notif)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS_ID,
                "Active Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live progress of TelegraphVault background downloads"
            }

            val doneChannel = NotificationChannel(
                CHANNEL_DONE_ID,
                "Completed Downloads",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications when Telegraph albums finish downloading"
            }

            notifManager.createNotificationChannel(progressChannel)
            notifManager.createNotificationChannel(doneChannel)
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }
}
