package com.telegraphvault.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object DownloadQueueStore {

    private val _state = MutableStateFlow(QueueUiState())
    val state: StateFlow<QueueUiState> = _state.asStateFlow()

    fun enqueue(job: DownloadJobState) {
        _state.update { cur ->
            cur.copy(queuedJobs = cur.queuedJobs + job)
        }
    }

    fun promoteToActive(jobId: String) {
        _state.update { cur ->
            val target = cur.queuedJobs.firstOrNull { it.id == jobId }
            val remaining = cur.queuedJobs.filterNot { it.id == jobId }
            cur.copy(
                activeJob = target?.copy(status = JobStatus.DOWNLOADING),
                queuedJobs = remaining
            )
        }
    }

    fun updateActive(transform: (DownloadJobState) -> DownloadJobState) {
        _state.update { cur ->
            val active = cur.activeJob ?: return@update cur
            cur.copy(activeJob = transform(active))
        }
    }

    fun finishActive(finalState: DownloadJobState) {
        _state.update { cur ->
            val updatedRecent = (listOf(finalState) + cur.recentJobs.filterNot { it.id == finalState.id }).take(20)
            cur.copy(
                activeJob = null,
                recentJobs = updatedRecent
            )
        }
    }

    fun clearPendingQueue() {
        _state.update { cur ->
            cur.copy(queuedJobs = emptyList())
        }
    }
}
