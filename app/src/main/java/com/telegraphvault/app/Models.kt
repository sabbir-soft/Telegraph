package com.telegraphvault.app

enum class MediaType {
    IMAGE,
    VIDEO
}

data class MediaItem(
    val index: Int,
    val url: String,
    val type: MediaType,
    val isAlreadySaved: Boolean = false
)

data class TelegraphAlbum(
    val sourceUrl: String,
    val title: String,
    val author: String?,
    val items: List<MediaItem>
)

enum class JobStatus {
    QUEUED,
    DOWNLOADING,
    COMPLETED,
    CANCELLED,
    ERROR
}

data class DownloadJobState(
    val id: String,
    val sourceUrl: String,
    val folderName: String,
    val displayPath: String,
    val total: Int,
    val downloaded: Int = 0,
    val skippedExisting: Int = 0,
    val failed: Int = 0,
    val status: JobStatus = JobStatus.QUEUED,
    val message: String = "কিউতে অপেক্ষমাণ..."
) {
    val processed: Int
        get() = downloaded + skippedExisting + failed
}

data class QueueUiState(
    val activeJob: DownloadJobState? = null,
    val queuedJobs: List<DownloadJobState> = emptyList(),
    val recentJobs: List<DownloadJobState> = emptyList()
) {
    val activeAndPendingCount: Int
        get() = (if (activeJob != null) 1 else 0) + queuedJobs.size
}

data class AlbumHistoryRecord(
    val sourceUrl: String,
    val folderName: String,
    val totalItems: Int,
    val savedCount: Int,
    val timestampMs: Long
)
