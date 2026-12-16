package ru.profstroyservices.armdriver.ui.assignment

import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal

import retrofit2.HttpException

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.profstroyservices.armdriver.data.repository.AssignmentPhase
import ru.profstroyservices.armdriver.data.repository.AssignmentPhotoCompletion
import ru.profstroyservices.armdriver.data.repository.PhotoKind
import ru.profstroyservices.armdriver.data.repository.AssignmentState
import ru.profstroyservices.armdriver.data.repository.AssignmentStateRepository
import ru.profstroyservices.armdriver.data.repository.EventQueueRepository
import ru.profstroyservices.armdriver.data.repository.EventTypes
import ru.profstroyservices.armdriver.data.repository.SendWorkTransition
import ru.profstroyservices.armdriver.data.repository.DRIVER_TIME_ZONE
import ru.profstroyservices.armdriver.data.repository.QueueRepository
import ru.profstroyservices.armdriver.data.repository.sameDriverReplacement
import ru.profstroyservices.armdriver.data.settings.DriverSettingsRepository
import ru.profstroyservices.armdriver.data.update.AppUpdater
import javax.inject.Inject
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

sealed interface AssignmentUiState {
    data object Loading : AssignmentUiState
    data class Error(val message: String) : AssignmentUiState
    data class Content(
        val state: AssignmentState,
        // Смена открыта по другой разнарядке — эту начать нельзя, пока та не
        // закончена: активной бывает только одна разнарядка.
        val otherOpenShiftLabel: String?,
        val replacementForDriver: Boolean,
        val continuesSameDriverShift: Boolean,
        val isLatestLoadingAttempt: Boolean
    ) : AssignmentUiState
}

@HiltViewModel
class AssignmentViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val states: AssignmentStateRepository,
    private val eventQueue: EventQueueRepository,
    private val queue: QueueRepository,
    private val settings: DriverSettingsRepository,
    private val photoCompletion: AssignmentPhotoCompletion,
    private val updater: AppUpdater,
    private val diagnostics: DiagnosticJournal,
    private val sendWorkTransition: SendWorkTransition
) : ViewModel() {

    private val assignmentId: String = checkNotNull(savedStateHandle["assignmentId"])

    // Первый сетевой запрос ещё идёт — пока разнарядки нет в кэше, это
    // «загрузка», а не «не найдена».
    private val refreshing = MutableStateFlow(true)
    private val unavailable = MutableStateFlow(false)
    private val loadingActionMutex = Mutex()

    val uiState: StateFlow<AssignmentUiState> =
        combine(states.observeStates(), refreshing, unavailable) { all, refreshing, unavailable ->
            val state = all.firstOrNull { it.id == assignmentId }
            when {
                state != null -> AssignmentUiState.Content(
                    state = state,
                    otherOpenShiftLabel = all
                        .firstOrNull { it.id != assignmentId && !it.assignment.isReadOnly && it.assignment.loadingTask == null && it.phase == AssignmentPhase.IN_SHIFT }
                        ?.label,
                    replacementForDriver = all.any { it.id == state.assignment.replacement?.id &&
                        it.assignment.driver.id == state.assignment.driver.id },
                    continuesSameDriverShift = sameDriverReplacement(state, all),
                    isLatestLoadingAttempt = state.assignment.loadingTask?.let { task ->
                        all.none { other -> other.assignment.loadingTask?.let {
                            it.slotId == task.slotId && it.attemptNumber > task.attemptNumber
                        } == true }
                    } ?: true
                )
                refreshing -> AssignmentUiState.Loading
                unavailable -> AssignmentUiState.Error("Разнарядка больше недоступна на этом телефоне.")
                else -> AssignmentUiState.Error("Нет связи и нет сохранённой разнарядки. Проверьте интернет.")
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AssignmentUiState.Loading)

    // При каждом возврате на экран: диспетчер правит разнарядку, новая
    // версия должна быть видна без перезапуска.
    fun refresh() {
        viewModelScope.launch {
            val error = states.refreshOne(assignmentId).exceptionOrNull()
            unavailable.value = error is HttpException && error.code() == 403
            refreshing.value = false
        }
    }

    fun onWorkAction() {
        val occurredAt = OffsetDateTime.now().toString()
        val state = (uiState.value as? AssignmentUiState.Content)?.state ?: return
        viewModelScope.launch { sendWorkTransition(state.id, state.assignment.version, occurredAt) }
    }

    fun onAcknowledge() = send(EventTypes.OZNAKOMLENIE) {
        it.phase == AssignmentPhase.NEW || (it.phase == AssignmentPhase.IN_SHIFT || it.hasWorkIntervals) && it.needsReacknowledge
    }

    fun onStartShift() = send(EventTypes.NACHALO_SMENY) { it.canStartShiftOn(LocalDate.now(DRIVER_TIME_ZONE)) }

    fun onLoadingAction(type: String, reason: String = "") {
        diagnostics.note("loading.action", "assignment_id" to assignmentId, "kind" to type)
        val occurredAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val content = uiState.value as? AssignmentUiState.Content ?: return
        val state = content.state
        val task = state.assignment.loadingTask ?: return
        if (state.assignment.isReadOnly || !content.isLatestLoadingAttempt || task.role != "Исполнитель" || task.state != "Назначена" ||
            state.loadingAction != null || state.assignment.status == "Отменена" || updater.blocksNewTrip()) {
            diagnostics.note("loading.blocked", "assignment_id" to assignmentId, "kind" to type,
                "status" to task.state, "role" to task.role, "reason" to "not_actionable")
            return
        }
        if (type !in setOf(EventTypes.POGRUZIL_DRUGUYU_MASHINU, EventTypes.NE_VYPOLNIL_POGRUZKU)) return
        val cleanReason = reason.trim()
        if (type == EventTypes.NE_VYPOLNIL_POGRUZKU && (cleanReason.isEmpty() || cleanReason.length > 500)) return
        viewModelScope.launch {
            loadingActionMutex.withLock {
                if (states.observeState(state.id).first()?.loadingAction != null) return@withLock
                val driverId = settings.driverId.first() ?: return@withLock
                eventQueue.enqueue(
                    type = type,
                    driverId = driverId,
                    assignmentId = state.id,
                    assignmentVersion = state.assignment.version,
                    slotId = task.slotId,
                    reason = if (type == EventTypes.NE_VYPOLNIL_POGRUZKU) cleanReason else null,
                    occurredAt = occurredAt
                )
                queue.flush()
                states.refreshOne(state.id)
            }
        }
    }

    private fun send(type: String, allowed: (AssignmentState) -> Boolean) {
        val occurredAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val content = uiState.value as? AssignmentUiState.Content ?: return
        diagnostics.note("assignment.action", "assignment_id" to assignmentId, "kind" to type)
        val blocked = when {
            content.state.assignment.isReadOnly -> "read_only"
            !allowed(content.state) -> "invalid_phase_or_date"
            type == EventTypes.NACHALO_SMENY && updater.blocksNewTrip() -> "mandatory_update"
            type == EventTypes.NACHALO_SMENY && content.continuesSameDriverShift -> "existing_shift"
            type == EventTypes.NACHALO_SMENY && content.otherOpenShiftLabel != null -> "another_shift_open"
            else -> null
        }
        if (blocked != null) {
            diagnostics.note("assignment.blocked", "assignment_id" to assignmentId, "kind" to type, "reason" to blocked)
            return
        }
        viewModelScope.launch {
            val driverId = settings.driverId.first() ?: return@launch
            if (type == EventTypes.NACHALO_SMENY && !content.state.canStartShiftOn(LocalDate.now(DRIVER_TIME_ZONE))) return@launch
            if (type == EventTypes.NACHALO_SMENY && !photoCompletion.isDone(content.state.id, PhotoKind.VEHICLE_KEYS)) {
                diagnostics.note("assignment.blocked", "assignment_id" to assignmentId, "kind" to type, "reason" to "vehicle_photos_missing")
                return@launch
            }
            eventQueue.enqueue(
                type = type,
                driverId = driverId,
                assignmentId = content.state.id,
                assignmentVersion = content.state.assignment.version,
                occurredAt = occurredAt
            )
            queue.flush()
        }
    }
}
