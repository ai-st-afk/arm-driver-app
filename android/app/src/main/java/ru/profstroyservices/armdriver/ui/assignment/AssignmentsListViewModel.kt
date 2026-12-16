package ru.profstroyservices.armdriver.ui.assignment

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.profstroyservices.armdriver.data.network.userMessage
import ru.profstroyservices.armdriver.data.repository.AssignmentPhase
import ru.profstroyservices.armdriver.data.repository.AssignmentState
import ru.profstroyservices.armdriver.data.repository.AssignmentStateRepository
import ru.profstroyservices.armdriver.data.repository.currentAssignment
import ru.profstroyservices.armdriver.ui.components.firstNotBlank
import ru.profstroyservices.armdriver.ui.components.formatPlanWindow
import ru.profstroyservices.armdriver.ui.components.tripsSummary
import javax.inject.Inject

data class AssignmentSummary(
    val id: String,
    val label: String,
    val departureDay: String,
    val statusLabel: String,
    val isCurrent: Boolean,
    // Принята, но смена ещё не начата — список подсвечивает такие жёлтым,
    // чтобы сразу было видно, что это предстоит, а не прошлое/текущее.
    val isPending: Boolean,
    // Краткий маршрут виден прямо в списке, включая завтрашнюю разнарядку
    // до ознакомления. Полные адреса и груз — внутри карточки.
    val tripsSummary: String?,
    val isLoadingTask: Boolean = false,
    val loadingSlotId: String? = null,
    val loadingPlate: String? = null,
    val vehicleLabel: String? = null,
    val usesWorkIntervals: Boolean = false,
    val plannedWork: String? = null
)

// При замене экипажа 1С присылает новую разнарядку рядом со старой.
// Старая смена ещё может ждать закрытия из 1С, поэтому остаётся текущей,
// но вкладка рейсов должна явно показать выбор новой разнарядки.
sealed interface AssignmentsListUiState {
    data object Loading : AssignmentsListUiState
    data class Loaded(
        val assignments: List<AssignmentSummary>,
        val current: AssignmentState?,
        // Последнее обновление не удалось (обычно нет сети). Пустой список
        // при этом значит «не знаем», а не «разнарядок нет».
        val refreshError: String? = null
    ) : AssignmentsListUiState
}

@HiltViewModel
class AssignmentsListViewModel @Inject constructor(
    private val states: AssignmentStateRepository
) : ViewModel() {

    private val refreshing = MutableStateFlow(true)
    private val refreshError = MutableStateFlow<String?>(null)

    val uiState: StateFlow<AssignmentsListUiState> =
        combine(states.observeStates(), refreshing, refreshError) { all, refreshing, error ->
            // Пока первый запрос не вернулся и кэш пуст — это загрузка, а не
            // «разнарядок нет».
            if (all.isEmpty() && refreshing) return@combine AssignmentsListUiState.Loading
            assignmentsListState(all).copy(refreshError = error)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AssignmentsListUiState.Loading)

    fun refresh() {
        viewModelScope.launch {
            refreshError.value = states.refresh().exceptionOrNull()?.userMessage()
            refreshing.value = false
        }
    }
}

// Вынесено из ViewModel как чистая функция — тестируется без Room/DataStore,
// по образцу currentAssignment() в AssignmentState.kt.
fun assignmentsListState(all: List<AssignmentState>): AssignmentsListUiState.Loaded {
    val current = currentAssignment(all)
    // У рабочих интервалов день текущей разнарядки виден первым даже до старта.
    // Номер и GUID удерживают порядок при получении новых версий.
    val currentWorkDay = current?.takeIf { it.hasWorkIntervals }?.assignment?.departureDay
    val ordered = all.sortedWith(
        compareBy<AssignmentState> { it.phase != AssignmentPhase.IN_SHIFT || it.assignment.loadingTask != null }
            .thenBy { it.assignment.departureDay != currentWorkDay }
            .thenByDescending { it.assignment.departureDay }
            .thenByDescending { it.assignment.loadingTask != null }
            .thenBy { it.assignment.loadingTask?.slotId ?: "" }
            .thenByDescending { it.assignment.loadingTask?.attemptNumber ?: 0 }
            .thenBy { it.id != current?.id }
            .thenBy { phaseOrder(it.phase) }
            .thenBy { it.label }
            .thenBy { it.id }
    )
    return AssignmentsListUiState.Loaded(
        assignments = ordered.map { state ->
            val assignment = state.assignment
            val intervals = assignment.workIntervals.mapNotNull {
                formatPlanWindow(it.planStart, it.planEnd, assignment.departureDay)
            }
            AssignmentSummary(
                id = state.id,
                label = state.label,
                departureDay = state.assignment.departureDay,
                statusLabel = state.assignment.loadingTask?.let { "Погрузка другого ТС · попытка ${it.attemptNumber} · ${it.state}" }
                    ?: when (state.assignment.viewerRole) {
                        "driver" -> statusLabel(state)
                        "trainee" -> "стажёр · только просмотр"
                        else -> "дополнительный водитель · только просмотр"
                    },
                isCurrent = state.id == current?.id,
                isPending = state.assignment.loadingTask == null && !state.assignment.isReadOnly &&
                    (state.phase == AssignmentPhase.NEW || state.phase == AssignmentPhase.ACCEPTED),
                tripsSummary = state.assignment.loadingTask?.let { "${state.assignment.vehicle.plate ?: state.assignment.vehicle.name.orEmpty()} · ${it.loadPoint} · ${if (it.role == "Исполнитель") "исполнитель" else "водитель доставки"}" }
                    ?: tripsSummary(state.trips.map { it.trip }),
                isLoadingTask = state.assignment.loadingTask != null,
                loadingSlotId = state.assignment.loadingTask?.slotId,
                loadingPlate = state.assignment.vehicle.plate,
                vehicleLabel = firstNotBlank(assignment.vehicle.plate, assignment.vehicle.name),
                usesWorkIntervals = state.hasWorkIntervals,
                plannedWork = if (assignment.loadingTask != null) null else
                    intervals.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                        ?: formatPlanWindow(assignment.planDepart, assignment.planReturn, assignment.departureDay)
            )
        },
        current = current
    )
}

private fun phaseOrder(phase: AssignmentPhase): Int = when (phase) {
    AssignmentPhase.IN_SHIFT -> 0
    AssignmentPhase.NEW, AssignmentPhase.ACCEPTED -> 1
    AssignmentPhase.FINISHED, AssignmentPhase.CANCELLED, AssignmentPhase.REPLACED -> 2
}
