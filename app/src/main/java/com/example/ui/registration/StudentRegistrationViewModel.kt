package com.example.ui.registration

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.RoomStudentRepository
import com.example.data.auth.SupabaseClientFactory
import com.example.data.registration.StudentRegistrationBatch
import com.example.data.registration.StudentRegistrationDecision
import com.example.data.registration.StudentRegistrationPayload
import com.example.data.registration.StudentRegistrationRequest
import com.example.data.registration.StudentRegistrationEvent
import com.example.data.registration.StudentRegistrationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

class StudentRegistrationViewModel(
    private val service: StudentRegistrationService,
    private val repository: RoomStudentRepository
) : ViewModel() {

    private val _batches = MutableStateFlow<List<StudentRegistrationBatch>>(emptyList())
    val batches: StateFlow<List<StudentRegistrationBatch>> = _batches.asStateFlow()

    private val _requests = MutableStateFlow<List<StudentRegistrationRequest>>(emptyList())
    val requests: StateFlow<List<StudentRegistrationRequest>> = _requests.asStateFlow()

    private val _history = MutableStateFlow<List<StudentRegistrationEvent>>(emptyList())
    val history: StateFlow<List<StudentRegistrationEvent>> = _history.asStateFlow()

    private val _historyLoading = MutableStateFlow(false)
    val historyLoading: StateFlow<Boolean> = _historyLoading.asStateFlow()

    private val _selectedBatch = MutableStateFlow<StudentRegistrationBatch?>(null)
    val selectedBatch: StateFlow<StudentRegistrationBatch?> = _selectedBatch.asStateFlow()

    private val _selectedRequests = MutableStateFlow<Map<String, StudentRegistrationRequest>>(emptyMap())
    val selectedRequests: StateFlow<Map<String, StudentRegistrationRequest>> = _selectedRequests.asStateFlow()

    private val _page = MutableStateFlow(0)
    val page: StateFlow<Int> = _page.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _submitting = MutableStateFlow(false)
    val submitting: StateFlow<Boolean> = _submitting.asStateFlow()

    private val _feedback = MutableStateFlow<String?>(null)
    val feedback: StateFlow<String?> = _feedback.asStateFlow()

    // Retain the same idempotency key and payload after an uncertain network result.
    private var pendingBatchId: String? = null
    private var pendingBatchRecords: List<StudentRegistrationPayload>? = null

    fun refreshBatches() {
        viewModelScope.launch {
            _loading.value = true
            try {
                _batches.value = service.fetchBatches()
                _feedback.value = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _feedback.value = "Could not load registration batches: ${error.localizedMessage ?: error.javaClass.simpleName}"
            } finally {
                _loading.value = false
            }
        }
    }

    fun openBatch(batch: StudentRegistrationBatch) {
        _selectedBatch.value = batch
        _selectedRequests.value = emptyMap()
        loadPage(0)
    }

    fun closeBatch() {
        _selectedBatch.value = null
        _requests.value = emptyList()
        _selectedRequests.value = emptyMap()
        _page.value = 0
    }

    fun loadPage(targetPage: Int) {
        val batch = _selectedBatch.value ?: return
        if (targetPage < 0) return
        viewModelScope.launch {
            _loading.value = true
            try {
                _requests.value = service.fetchRequests(batch.id, targetPage)
                _page.value = targetPage
                _feedback.value = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _feedback.value = "Could not load student records: ${error.localizedMessage ?: error.javaClass.simpleName}"
            } finally {
                _loading.value = false
            }
        }
    }

    fun loadHistory(requestId: String) {
        viewModelScope.launch {
            _historyLoading.value = true
            try {
                _history.value = service.fetchRequestEvents(requestId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _feedback.value = "Could not load registration history: ${error.localizedMessage ?: error.javaClass.simpleName}"
                _history.value = emptyList()
            } finally {
                _historyLoading.value = false
            }
        }
    }

    fun clearHistory() {
        _history.value = emptyList()
    }

    fun toggleSelection(request: StudentRegistrationRequest) {
        _selectedRequests.value = _selectedRequests.value.toMutableMap().apply {
            if (containsKey(request.id)) remove(request.id) else put(request.id, request)
        }
    }

    fun selectCurrentPage() {
        val batchId = _selectedBatch.value?.id ?: return
        _selectedRequests.value = _selectedRequests.value.toMutableMap().apply {
            _requests.value
                .filter { it.currentBatchId == batchId && it.status == "PENDING" }
                .forEach { put(it.id, it) }
        }
    }

    fun clearSelection() {
        _selectedRequests.value = emptyMap()
    }

    fun submitBatch(
        records: List<StudentRegistrationPayload>,
        onSuccess: () -> Unit = {}
    ) {
        if (_submitting.value || records.isEmpty()) return
        val batchId = if (pendingBatchRecords == records && pendingBatchId != null) {
            pendingBatchId!!
        } else {
            UUID.randomUUID().toString().also {
                pendingBatchId = it
                pendingBatchRecords = records.toList()
            }
        }
        viewModelScope.launch {
            _submitting.value = true
            try {
                service.submitBatch(records, batchId)
                pendingBatchId = null
                pendingBatchRecords = null
                _feedback.value = "Submitted ${records.size} student records. Batch reference: ${batchId.take(8)}"
                onSuccess()
                refreshBatches()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Keep the same batch ID so a retry cannot create a duplicate inbox task.
                _feedback.value = "Batch submission was not confirmed. You can retry safely. Details: ${error.localizedMessage ?: error.javaClass.simpleName}"
            } finally {
                _submitting.value = false
            }
        }
    }

    fun approveSelected() = decideSelected("APPROVED", null)

    fun rejectSelected(reason: String) {
        val cleanReason = reason.trim()
        if (cleanReason.isBlank()) {
            _feedback.value = "Enter a rejection reason before continuing."
            return
        }
        decideSelected("REJECTED", cleanReason)
    }

    private fun decideSelected(decision: String, reason: String?) {
        val batch = _selectedBatch.value ?: return
        val selected = _selectedRequests.value.values
            .filter { it.currentBatchId == batch.id && it.status == "PENDING" }
            .distinctBy { it.id }
        if (selected.isEmpty() || _submitting.value) return

        viewModelScope.launch {
            _submitting.value = true
            var completed = 0
            try {
                selected.chunked(50).forEach { chunk ->
                    service.decideBatchChunk(
                        batch.id,
                        chunk.map {
                            StudentRegistrationDecision(
                                requestId = it.id,
                                decision = decision,
                                reason = reason
                            )
                        }
                    )
                    completed += chunk.size
                    _selectedRequests.value = _selectedRequests.value - chunk.map { it.id }.toSet()
                }

                // Approved records become visible in the local roster only after
                // the server transaction succeeds and the normal roster sync runs.
                val sync = repository.syncWithCloud()
                _feedback.value = if (sync.isSuccess) {
                    "$completed records processed: ${decision.lowercase()}."
                } else {
                    "$completed decisions saved on the server. Local roster sync is pending."
                }
                loadPage(_page.value)
                refreshBatches()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _feedback.value = if (completed > 0) {
                    "$completed decisions were saved. Remaining decisions were not confirmed. Retry the remaining selection. Details: ${error.localizedMessage ?: error.javaClass.simpleName}"
                } else {
                    "No decisions were confirmed: ${error.localizedMessage ?: error.javaClass.simpleName}"
                }
                loadPage(_page.value)
                refreshBatches()
            } finally {
                _submitting.value = false
            }
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    companion object {
        fun factory(context: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val appContext = context.applicationContext
                    val repository = RoomStudentRepository.getInstance(appContext)
                    val service = StudentRegistrationService(
                        SupabaseClientFactory.getInstance(appContext)
                    )
                    return StudentRegistrationViewModel(service, repository) as T
                }
            }
    }
}
