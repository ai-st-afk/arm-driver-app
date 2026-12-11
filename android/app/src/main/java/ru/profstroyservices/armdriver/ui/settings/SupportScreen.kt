package ru.profstroyservices.armdriver.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import ru.profstroyservices.armdriver.data.network.SupportActionDto
import ru.profstroyservices.armdriver.data.network.SupportInstallationsDto
import ru.profstroyservices.armdriver.data.network.SupportSnapshotDto
import ru.profstroyservices.armdriver.data.repository.DRIVER_TIME_ZONE
import ru.profstroyservices.armdriver.ui.components.formatDepartureDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

@Composable
fun SupportScreen(onClose: () -> Unit, viewModel: SupportViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsState()
    var password by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    val back = {
        when {
            state.snapshot != null -> viewModel.closeSnapshot()
            state.installations != null -> viewModel.closeInstallations()
            else -> onClose()
        }
    }

    BackHandler(onBack = back)
    LaunchedEffect(state.authorized) {
        if (state.authorized) password = ""
    }
    DisposableEffect(viewModel) {
        onDispose { viewModel.lock() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        password = ""
        viewModel.lock()
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Служебный просмотр", style = MaterialTheme.typography.headlineSmall)
            val snapshot = state.snapshot
            val installations = state.installations
            if (installations != null) {
                SupportInstallations(installations, state.busy) { viewModel.openInstallations(password) }
            } else if (snapshot != null) {
                SupportDetails(snapshot, state.busy, onRefresh = { viewModel.open(snapshot.assignment) })
            } else {
                if (!state.authorized) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it.take(128) },
                        label = { Text("Служебный пароль") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedButton(
                    onClick = { viewModel.openInstallations(password) },
                    enabled = !state.busy && (state.authorized || password.isNotEmpty()),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Установки и версии")
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(64) },
                    label = { Text("Фамилия или номер разнарядки") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = { viewModel.search(query, password) },
                    enabled = !state.busy && query.isNotBlank() && (state.authorized || password.isNotEmpty()),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (state.busy) "Ищем…" else "Найти")
                }
                val matches = state.matches
                if (matches != null && matches.isEmpty()) Text("Разнарядки не найдены.")
                matches.orEmpty().forEach { row ->
                    OutlinedButton(
                        onClick = { viewModel.open(row) },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("№${row.number} · ${row.driverName}\n${formatDepartureDate(row.departureDay)} · ${row.plate}")
                    }
                }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = back, modifier = Modifier.fillMaxWidth()) {
                Text(when {
                    installations != null -> "Назад"
                    snapshot != null -> "К результатам поиска"
                    else -> "Закрыть"
                })
            }
        }
    }
}

@Composable
private fun SupportInstallations(result: SupportInstallationsDto, busy: Boolean, onRefresh: () -> Unit) {
    val channel = if (result.channel == "test3") "Тестовая база · test3" else "Рабочая база"
    Text("Установки и версии", style = MaterialTheme.typography.titleLarge)
    Text(channel)
    OutlinedButton(onClick = onRefresh, enabled = !busy) {
        Text(if (busy) "Загружаем…" else "Обновить список")
    }
    if (result.installations.isEmpty()) Text("Установки ещё не выходили на связь.")
    result.installations.forEach { row ->
        HorizontalDivider()
        val model = listOfNotNull(row.manufacturer, row.model).filter(String::isNotBlank).distinct()
        Text(
            (model + "Установка …${row.deviceId.takeLast(8)}").joinToString(" · "),
            style = MaterialTheme.typography.titleSmall
        )
        val account = row.driverName ?: row.driverId?.let { "ID …${it.takeLast(8)}" } ?: "не указан"
        Text("Последний аккаунт · $account")
        val version = row.version?.let { "Версия $it" } ?: "Версия неизвестна"
        Text(listOfNotNull(version, row.androidApi?.let { "Android API $it" }).joinToString(" · "))
        row.versionSeen?.let { Text("Версия зафиксирована · ${supportTime(it)}", style = MaterialTheme.typography.bodySmall) }
        Text("Последняя связь · ${supportTime(row.lastSeen)}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SupportDetails(snapshot: SupportSnapshotDto, busy: Boolean, onRefresh: () -> Unit) {
    val assignment = snapshot.assignment
    Text("Разнарядка №${assignment.number} · ${assignment.driverName}", style = MaterialTheme.typography.titleLarge)
    Text("${formatDepartureDate(assignment.departureDay)} · ${assignment.plate}")
    val shift = when {
        snapshot.shiftClosed -> "смена закрыта"
        !snapshot.keysIssued -> "ожидает выдачи ключей"
        snapshot.shiftStarted -> "смена идёт"
        else -> "ожидает начала смены"
    }
    Text("Версия ${snapshot.version} · ${snapshot.status} · $shift")
    Text("Фото после выдачи ключей · ${snapshot.keysPhotos}/4 принято 1С")
    Text("Фото перед медиком · ${snapshot.medicPhotos}/4 принято 1С")
    OutlinedButton(onClick = onRefresh, enabled = !busy) {
        Text(if (busy) "Обновляем…" else "Обновить")
    }
    HorizontalDivider()
    Text("Этапы по данным 1С", style = MaterialTheme.typography.titleMedium)
    if (snapshot.trips.isEmpty()) Text("Ездок в разнарядке нет.")
    snapshot.trips.forEach { trip ->
        Text("Ездка ${trip.order} · ${trip.status}", style = MaterialTheme.typography.titleSmall)
        val facts = listOf(
            "Прибыл на погрузку" to trip.stages?.arrivedLoad,
            "Загрузился, в пути" to trip.stages?.loaded,
            "Прибыл на разгрузку" to trip.stages?.arrivedUnload,
            "Разгрузился" to trip.stages?.unloaded
        ).filter { !it.second.isNullOrBlank() }
        if (facts.isEmpty()) Text("Фактов этапов пока нет.")
        facts.forEach { (label, time) ->
            Text("$label · ${supportTime(time.orEmpty())}", style = MaterialTheme.typography.bodySmall)
        }
        trip.nextStage?.takeIf(String::isNotBlank)?.let {
            Text("Следующий этап · ${eventLabel(it)}", style = MaterialTheme.typography.bodySmall)
        }
    }
    HorizontalDivider()
    Text("Журнал телефонов", style = MaterialTheme.typography.titleMedium)
    if (snapshot.devices.isEmpty()) Text("Журнал с телефона пока не получен.")
    snapshot.devices.forEach { device ->
        Text("Телефон ${device.deviceId.take(8)} · ${device.version}", style = MaterialTheme.typography.titleSmall)
        Text("Последняя связь · ${supportTime(device.lastSeen)}", style = MaterialTheme.typography.bodySmall)
        if (device.actions.isEmpty()) Text("По этой разнарядке записей пока нет.", style = MaterialTheme.typography.bodySmall)
        device.actions.forEach { action ->
            Text(supportActionLine(action), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun supportActionLine(action: SupportActionDto): String {
    val label = when (action.action) {
        "trip.action", "assignment.action" -> "Водитель нажал"
        "trip.failure_action" -> "Водитель сообщил о срыве"
        "trip.blocked", "trip.failure_blocked", "assignment.blocked" -> "Приложение заблокировало действие"
        "event.queued" -> "Событие сохранено на телефоне"
        "event.upload_started" -> "Началась отправка события"
        "event.upload_failed" -> "Событие не отправилось"
        "event.confirmed" -> "1С приняла событие"
        "event.rejected" -> "1С отклонила событие"
        "photo.requested" -> "Открыта камера"
        "photo.queued" -> "Фото сохранено на телефоне"
        "photo.confirmed" -> "1С приняла фото"
        "photo.upload_failed" -> "Фото не отправилось"
        "photo.save_interrupted" -> "Сохранение фото прервано"
        "photo.file_missing" -> "Файл фото отсутствует на телефоне"
        else -> action.action
    }
    val reason = when (action.reason) {
        "vehicle_photos_missing" -> "не хватает фото машины"
        "SocketTimeoutException" -> "сервер не ответил вовремя"
        "UnknownHostException", "ConnectException" -> "нет связи со шлюзом"
        "stage_not_available" -> "этап недоступен"
        "mandatory_update" -> "требуется обновление приложения"
        "one_c_rejected" -> ""
        else -> action.reason
    }
    return listOf(supportTime(action.time), label, eventLabel(action.kind), action.stage, reason)
        .filter(String::isNotBlank).joinToString(" · ")
}

private fun eventLabel(code: String): String = when (code) {
    "ПрибылНаПогрузку" -> "Прибыл на погрузку"
    "ЗагрузилсяВПуть" -> "Загрузился, в пути"
    "ПрибылНаРазгрузку" -> "Прибыл на разгрузку"
    "НачалоСмены" -> "Начать смену"
    "vehicle_keys" -> "Фото после выдачи ключей"
    "vehicle_medic" -> "Фото перед медиком"
    "free" -> "Свободное фото"
    else -> code
}

private val supportTimeFormat = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss")

private fun supportTime(value: String): String =
    runCatching { OffsetDateTime.parse(value).atZoneSameInstant(DRIVER_TIME_ZONE).format(supportTimeFormat) }
        .getOrDefault(value)
