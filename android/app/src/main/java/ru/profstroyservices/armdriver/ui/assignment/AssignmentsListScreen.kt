package ru.profstroyservices.armdriver.ui.assignment

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import ru.profstroyservices.armdriver.ui.components.assignmentDateLabel
import ru.profstroyservices.armdriver.ui.theme.statusActiveColor
import ru.profstroyservices.armdriver.ui.theme.statusPendingColor
import ru.profstroyservices.armdriver.ui.theme.statusPendingContainer

enum class GateMode {
    // Вкладка «Разнарядка»: одна разнарядка — сразу она. Несколько — всегда
    // список (текущая первой): при замене экипажа 1С присылает новую рядом
    // со старой, и водитель должен видеть обе, а не застрять на одной.
    ASSIGNMENTS,

    // Вкладка «Мои рейсы»: только рейсы текущей разнарядки. Нет текущей —
    // пусто, пока диспетчер не пришлёт новую.
    TRIPS
}

@Composable
fun AssignmentsGate(
    mode: GateMode,
    onOpen: (assignmentId: String) -> Unit,
    onSelectFromList: (assignmentId: String) -> Unit,
    viewModel: AssignmentsListViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    Scaffold { innerPadding ->
        when (val state = uiState) {
            is AssignmentsListUiState.Loading -> Column(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) { CircularProgressIndicator() }

            is AssignmentsListUiState.Loaded -> {
                val target = when (mode) {
                    GateMode.TRIPS -> state.current?.id
                    GateMode.ASSIGNMENTS -> state.assignments.singleOrNull()?.id
                }
                when {
                    target != null -> LaunchedEffect(target) { onOpen(target) }
                    // Показывать нечего, и обновиться не вышло — честно
                    // говорим «не загрузилось», а не «разнарядок нет».
                    state.refreshError != null &&
                        (mode == GateMode.TRIPS || state.assignments.isEmpty()) -> RefreshFailedState(
                        reason = state.refreshError,
                        onRetry = viewModel::refresh,
                        modifier = Modifier.padding(innerPadding)
                    )
                    mode == GateMode.TRIPS -> EmptyState(
                        text = "Нет активной разнарядки.\nРейсы появятся здесь, когда диспетчер пришлёт новую.",
                        modifier = Modifier.padding(innerPadding)
                    )
                    state.assignments.isEmpty() -> EmptyState(
                        text = "Разнарядок пока нет",
                        modifier = Modifier.padding(innerPadding)
                    )
                    else -> AssignmentsList(
                        assignments = state.assignments,
                        onSelect = onSelectFromList,
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }
    }
}

@Composable
private fun RefreshFailedState(reason: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Не удалось загрузить разнарядки",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center
        )
        Text(text = reason, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth().height(64.dp)) {
            Text("Повторить", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun EmptyState(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
    }
}

// Лента по дате выезда вместо плоского списка — список на телефон и так
// короткий (шлюз отдаёт только окно 48 часов), но даже 2-3 разнарядки на
// разные дни читаются как каша без заголовков (замена экипажа в тот же
// день, разнарядка на завтра пришла с вечера).
@Composable
private fun AssignmentsList(
    assignments: List<AssignmentSummary>,
    onSelect: (String) -> Unit,
    notice: String? = null,
    modifier: Modifier = Modifier
) {
    // groupBy сохраняет порядок первого появления ключа — список уже
    // отсортирован хронологически во ViewModel, секции идут в том же порядке.
    val sections = assignments.groupBy { it.departureDay }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        notice?.let { text ->
            item(key = "notice") {
                Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
        sections.forEach { (departureDay, dayAssignments) ->
            item(key = "header-$departureDay") {
                Text(
                    text = assignmentDateLabel(departureDay),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            dayAssignments.groupBy { it.loadingSlotId ?: it.id }.forEach { (slotId, group) ->
                if (group.first().isLoadingTask) {
                    item(key = "slot-$slotId") {
                        Text("Погрузка другого ТС · ${group.first().loadingPlate.orEmpty()} · слот ${slotId.take(8)}",
                            style = MaterialTheme.typography.titleSmall)
                    }
                }
                items(group, key = { it.id }) { summary ->
                    AssignmentSummaryCard(summary = summary, onClick = { onSelect(summary.id) })
                }
            }
        }
    }
}

@Composable
private fun AssignmentSummaryCard(summary: AssignmentSummary, onClick: () -> Unit) {
    // Принята, но смена не начата — жёлтый фон, не только бордер у текущей:
    // в списке из нескольких разнарядок такую нужно заметить сразу, не
    // открывая её.
    val containerColor = when {
        summary.usesWorkIntervals -> MaterialTheme.colorScheme.secondaryContainer
        summary.isPending -> statusPendingContainer()
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val statusColor = when {
        summary.usesWorkIntervals -> MaterialTheme.colorScheme.onSecondaryContainer
        summary.isPending -> statusPendingColor()
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val assignmentNumber = "Разнарядка № ${summary.label}"
    val vehicle = summary.vehicleLabel?.takeUnless { summary.isLoadingTask }
    val heading = if (summary.isLoadingTask) "Погрузка другого ТС" else vehicle ?: assignmentNumber
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = if (summary.isCurrent) BorderStroke(2.dp, statusActiveColor()) else null
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(heading, style = if (vehicle != null) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium)
            Text(
                text = if (summary.isCurrent) "текущая · ${summary.statusLabel}" else summary.statusLabel,
                style = MaterialTheme.typography.bodySmall,
                color = statusColor
            )
            if (vehicle != null) {
                Text(assignmentNumber, style = MaterialTheme.typography.bodyMedium)
            }
            summary.plannedWork?.let { schedule ->
                Text("План работы · $schedule", style = MaterialTheme.typography.bodyMedium,
                    color = statusColor, fontWeight = FontWeight.SemiBold)
            }
            if (summary.tripsSummary != null) {
                Text(
                    text = summary.tripsSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (summary.usesWorkIntervals) statusColor else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
