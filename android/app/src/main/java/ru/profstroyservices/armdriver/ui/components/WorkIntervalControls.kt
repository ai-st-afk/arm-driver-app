package ru.profstroyservices.armdriver.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.profstroyservices.armdriver.data.network.WorkIntervalDto
import ru.profstroyservices.armdriver.data.repository.AssignmentState
import ru.profstroyservices.armdriver.data.repository.DRIVER_TIME_ZONE
import ru.profstroyservices.armdriver.data.repository.EventTypes
import ru.profstroyservices.armdriver.data.repository.WORK_ACTIVE
import ru.profstroyservices.armdriver.data.repository.WORK_COMPLETE
import ru.profstroyservices.armdriver.data.repository.WORK_PAUSED
import ru.profstroyservices.armdriver.data.repository.WORK_WAITING
import ru.profstroyservices.armdriver.data.repository.workTransition
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

fun workStatusLabel(state: AssignmentState): String? =
    if (state.replaced || state.cancelledByDispatcher || state.assignment.shiftClosed) null
    else when (state.assignment.workState) {
        WORK_WAITING -> "ожидает начала"
        WORK_ACTIVE -> "в работе"
        WORK_PAUSED -> "на паузе"
        WORK_COMPLETE -> "работа завершена"
        else -> null
    }

fun WorkIntervalDto.planLabel(): String {
    val clock = DateTimeFormatter.ofPattern("HH:mm")
    fun time(value: String?): String? = value?.let {
        runCatching { OffsetDateTime.parse(it).atZoneSameInstant(DRIVER_TIME_ZONE).format(clock) }.getOrNull()
    }
    return listOfNotNull(time(planStart), time(planEnd)).joinToString("–")
}

@Composable
fun WorkIntervalControls(
    state: AssignmentState,
    keysPhotoDone: Boolean,
    onAction: () -> Unit,
    today: LocalDate = LocalDate.now(DRIVER_TIME_ZONE),
    showSchedule: Boolean = false
) {
    val status = workStatusLabel(state) ?: return
    val transition = state.workTransition(today)
    Surface(color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("№ ${state.label} · ${state.assignment.vehicle.plate ?: state.assignment.vehicle.name.orEmpty()}",
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(status.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium)
            if (showSchedule) {
                state.assignment.workIntervals.forEach { interval ->
                    val plan = formatPlanWindow(interval.planStart, interval.planEnd, state.assignment.departureDay)
                    Text(listOfNotNull(plan?.let { "План · $it" }, interval.state).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            if (transition != null && !state.workTransitionPending) {
                val photoBlock = transition.eventType != EventTypes.PAUSE_WORK && !keysPhotoDone
                Button(onClick = onAction, enabled = transition.blockedReason == null && !photoBlock,
                    modifier = Modifier.fillMaxWidth()) { Text(transition.title) }
                val reason = transition.blockedReason ?: "Сначала сфотографируйте машину с четырёх сторон".takeIf { photoBlock }
                reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer) }
            }
            if (state.workTransitionPending) Text("Ожидает подтверждения 1С и обновления разнарядок")
            state.workTransitionError?.takeUnless { state.workTransitionPending }?.let {
                Text("1С отклонила действие. $it", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
