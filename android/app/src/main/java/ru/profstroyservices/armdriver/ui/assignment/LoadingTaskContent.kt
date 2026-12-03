package ru.profstroyservices.armdriver.ui.assignment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.profstroyservices.armdriver.data.repository.EventTypes

@Composable
fun LoadingTaskContent(content: AssignmentUiState.Content, onAction: (String, String) -> Unit) {
    val assignment = content.state.assignment
    val task = assignment.loadingTask ?: return
    var reasonDialog by remember(assignment.id) { mutableStateOf(false) }
    var reason by remember(assignment.id) { mutableStateOf("") }
    val action = content.state.loadingAction
    val canAct = !assignment.isReadOnly && task.role == "Исполнитель" && task.state == "Назначена" &&
        assignment.status != "Отменена" && content.isLatestLoadingAttempt && action == null

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Погрузка другого ТС", style = MaterialTheme.typography.headlineSmall)
        Text("Машина: ${assignment.vehicle.plate ?: assignment.vehicle.name.orEmpty()}", style = MaterialTheme.typography.titleLarge)
        Text("Пункт погрузки: ${task.loadPoint}", style = MaterialTheme.typography.bodyLarge)
        Text("Попытка №${task.attemptNumber} · ${task.state}")
        Text(if (assignment.isReadOnly) "Только просмотр" else if (task.role == "Исполнитель") "Вы назначены исполнителем" else "Информация для водителя доставки")
        task.fact?.takeIf { it.isNotBlank() }?.let { Text("Время: $it") }
        task.reason?.takeIf { it.isNotBlank() }?.let { Text("Причина: $it") }
        assignment.cancelReason?.takeIf { it.isNotBlank() }?.let { Text("Причина отмены: $it") }
        if (!content.isLatestLoadingAttempt) Text("Предыдущая попытка. Текущая попытка показана отдельно.")
        if (action != null && task.state == "Назначена") {
            Text(if (action.sent) "Отметка принята, ждём обновления от 1С" else if (action.lastError != null)
                "Отметка не принята: ${action.lastError}" else "Отметка сохранена и ожидает отправки")
        }
        if (canAct) {
            Button(
                onClick = { onAction(EventTypes.POGRUZIL_DRUGUYU_MASHINU, "") },
                modifier = Modifier.fillMaxWidth().height(64.dp)
            ) { Text("Погрузил") }
            OutlinedButton(onClick = { reasonDialog = true }, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                Text("Не выполнил")
            }
        }
    }
    if (reasonDialog) {
        AlertDialog(
            onDismissRequest = { reasonDialog = false },
            title = { Text("Почему не выполнили погрузку?") },
            text = {
                OutlinedTextField(
                    value = reason,
                    onValueChange = { if (it.length <= 500) reason = it },
                    label = { Text("Причина") },
                    supportingText = { Text("${reason.length}/500") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onAction(EventTypes.NE_VYPOLNIL_POGRUZKU, reason.trim())
                        reasonDialog = false
                    },
                    enabled = reason.isNotBlank()
                ) { Text("Отправить") }
            },
            dismissButton = { TextButton(onClick = { reasonDialog = false }) { Text("Отмена") } }
        )
    }
}
