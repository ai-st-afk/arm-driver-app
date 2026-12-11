package ru.profstroyservices.armdriver.ui.assignment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.profstroyservices.armdriver.data.repository.AssignmentState
import ru.profstroyservices.armdriver.ui.components.CargoDetails
import ru.profstroyservices.armdriver.ui.components.LabeledField
import ru.profstroyservices.armdriver.ui.components.formatDepartureDate
import ru.profstroyservices.armdriver.ui.components.formatTime
import ru.profstroyservices.armdriver.ui.components.pointLabel

@Composable
fun ReadOnlyAssignmentContent(state: AssignmentState) {
    val assignment = state.assignment
    Text("Разнарядка № ${state.label}", style = MaterialTheme.typography.headlineSmall)
    Text("Маршрут для просмотра. Отметки и фото отправляет водитель.", style = MaterialTheme.typography.bodyMedium)
    LabeledField("Дата выезда", formatDepartureDate(assignment.departureDay))
    LabeledField("Водитель", assignment.driver.name ?: assignment.driver.id)
    LabeledField("Машина", listOfNotNull(assignment.vehicle.name, assignment.vehicle.plate).joinToString(" "))
    LabeledField("Статус разнарядки", assignment.status)
    assignment.planDepart?.let { LabeledField("План выезда", formatTime(it) ?: it) }
    assignment.planReturn?.let { LabeledField("План возврата", formatTime(it) ?: it) }
    state.trips.sortedWith(compareBy({ it.trip.order }, { it.trip.id })).forEach { progress ->
        val trip = progress.trip
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Рейс ${trip.order} · ${trip.status}", style = MaterialTheme.typography.titleMedium)
                LabeledField("Погрузка", pointLabel(trip.loadPoint))
                LabeledField("Разгрузка", pointLabel(trip.unloadPoint))
                trip.planLoad?.let { LabeledField("План погрузки", formatTime(it) ?: it) }
                trip.planUnload?.let { LabeledField("План разгрузки", formatTime(it) ?: it) }
                trip.trailer.plate?.takeIf { it.isNotBlank() }?.let { LabeledField("Прицеп", it) }
                trip.customer?.takeIf { it.isNotBlank() }?.let { LabeledField("Заказчик", it) }
                trip.cancelReason?.takeIf { it.isNotBlank() }?.let { LabeledField("Причина снятия", it) }
                val stages = trip.stages
                stages?.arrivedLoad?.takeIf { it.isNotBlank() }?.let { LabeledField("Прибыл на погрузку", formatTime(it) ?: it) }
                stages?.loaded?.takeIf { it.isNotBlank() }?.let { LabeledField("Загрузился", formatTime(it) ?: it) }
                stages?.arrivedUnload?.takeIf { it.isNotBlank() }?.let { LabeledField("Прибыл на разгрузку", formatTime(it) ?: it) }
                stages?.unloaded?.takeIf { it.isNotBlank() }?.let { LabeledField("Разгрузился", formatTime(it) ?: it) }
                CargoDetails(trip.cargo.positions, trip.cargo.weight, trip.cargo.volume, trip.cargo.composition)
            }
        }
    }
}
