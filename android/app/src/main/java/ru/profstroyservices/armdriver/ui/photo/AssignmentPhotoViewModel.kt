package ru.profstroyservices.armdriver.ui.photo

import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.profstroyservices.armdriver.data.repository.AssignmentPhotoCompletion
import ru.profstroyservices.armdriver.data.repository.DocumentRepository
import ru.profstroyservices.armdriver.data.repository.PhotoKind
import ru.profstroyservices.armdriver.data.repository.QueueRepository
import ru.profstroyservices.armdriver.data.repository.requiredVehiclePhotoKinds
import ru.profstroyservices.armdriver.data.repository.vehiclePhotoSides
import ru.profstroyservices.armdriver.data.settings.DriverSettingsRepository
import ru.profstroyservices.armdriver.data.update.AppUpdater
import ru.profstroyservices.armdriver.ui.camera.PhotoCaptureResult
import java.io.File
import javax.inject.Inject

@HiltViewModel
class AssignmentPhotoViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val documents: DocumentRepository,
    private val completedPhotos: AssignmentPhotoCompletion,
    private val settings: DriverSettingsRepository,
    private val queue: QueueRepository,
    private val updater: AppUpdater,
    private val diagnostics: DiagnosticJournal
) : ViewModel() {
    val assignmentId: String = checkNotNull(savedStateHandle["assignmentId"])
    val completed: StateFlow<Set<PhotoKind>> = completedPhotos.observe(assignmentId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    val busy = MutableStateFlow(false)
    val notice = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            completedPhotos.observe(assignmentId).collect { kinds ->
                for (kind in listOf(PhotoKind.VEHICLE_KEYS, PhotoKind.VEHICLE_MEDIC)) {
                    diagnostics.note("photo.completion_changed", "assignment_id" to assignmentId,
                        "kind" to kind.code, "confirmed" to (kind in kinds))
                }
            }
        }
    }

    fun cameraRequested(kind: PhotoKind) {
        diagnostics.note("photo.requested", "assignment_id" to assignmentId, "kind" to kind.code)
    }

    fun cameraDenied() {
        diagnostics.note("photo.permission_denied", "assignment_id" to assignmentId)
    }

    fun holdUpdates(): () -> Unit = updater.holdInstall()

    fun submitCamera(kind: PhotoKind, result: PhotoCaptureResult) {
        diagnostics.note("photo.camera_result", "assignment_id" to assignmentId,
            "kind" to kind.code, "count" to result.photos.size, "confirmed" to result.completed)
        if (!result.completed || result.photos.size != vehiclePhotoSides.size || result.photos.any { it.kind != kind }) {
            result.photos.forEach { File(it.path).delete() }
            if (kind in requiredVehiclePhotoKinds) {
                notice.value = "Комплект не сохранён. Чтобы зачесть фото, снимите все четыре стороны машины."
            }
            return
        }
        save(kind, result.photos.mapIndexed { index, photo ->
            File(photo.path) to vehiclePhotoSides[index]
        })
    }

    private fun save(kind: PhotoKind, photos: List<Pair<File, String?>>) {
        if (busy.value) return
        diagnostics.note("photo.save_started", "assignment_id" to assignmentId, "kind" to kind.code, "count" to photos.size)
        busy.value = true
        notice.value = null
        viewModelScope.launch {
            var enqueued = false
            try {
                val driverId = settings.driverId.first() ?: error("Телефон не привязан к водителю")
                // После съёмки запись должна завершиться даже при уходе с экрана.
                withContext(NonCancellable) {
                    documents.enqueueAssignmentPhotos(photos, driverId, assignmentId, kind)
                    enqueued = true
                }
                notice.value = "Комплект из четырёх фото сохранён и отправляется"
                queue.flush()
            } catch (error: Exception) {
                diagnostics.note("photo.save_interrupted", "assignment_id" to assignmentId,
                    "kind" to kind.code, "exception" to error.javaClass.simpleName, "confirmed" to enqueued)
                if (error is CancellationException) throw error
                if (!enqueued) photos.forEach { it.first.delete() }
                notice.value = "Не удалось добавить фото: ${error.message ?: "неизвестная ошибка"}"
            } finally {
                busy.value = false
            }
        }
    }
}
