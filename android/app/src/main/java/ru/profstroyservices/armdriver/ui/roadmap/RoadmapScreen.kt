package ru.profstroyservices.armdriver.ui.roadmap

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.profstroyservices.armdriver.data.network.PointDto
import ru.profstroyservices.armdriver.data.network.TripDto
import ru.profstroyservices.armdriver.data.repository.WORK_COMPLETE
import ru.profstroyservices.armdriver.ui.components.WorkIntervalControls
import ru.profstroyservices.armdriver.ui.components.workStatusLabel
import ru.profstroyservices.armdriver.ui.components.planLabel
import ru.profstroyservices.armdriver.data.repository.AssignmentPhase
import ru.profstroyservices.armdriver.data.repository.AssignmentState
import ru.profstroyservices.armdriver.data.repository.EventTypes
import ru.profstroyservices.armdriver.data.repository.TripProgress
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import ru.profstroyservices.armdriver.data.repository.CapturedPhoto
import ru.profstroyservices.armdriver.data.repository.PhotoKind
import ru.profstroyservices.armdriver.ui.camera.CapturePhotos
import ru.profstroyservices.armdriver.ui.camera.PhotoCaptureRequest
import ru.profstroyservices.armdriver.ui.camera.rememberCameraAccess
import ru.profstroyservices.armdriver.ui.photo.AssignmentPhotoControls
import ru.profstroyservices.armdriver.ui.photo.AssignmentPhotoViewModel
import ru.profstroyservices.armdriver.ui.components.CallDispatcherButton
import ru.profstroyservices.armdriver.ui.components.LabeledField
import ru.profstroyservices.armdriver.ui.components.CargoDetails
import ru.profstroyservices.armdriver.ui.components.DriverTripComment
import ru.profstroyservices.armdriver.ui.components.TripContacts
import ru.profstroyservices.armdriver.ui.components.firstNotBlank
import ru.profstroyservices.armdriver.ui.components.formatEventDateTime
import ru.profstroyservices.armdriver.ui.components.formatTime
import ru.profstroyservices.armdriver.ui.components.pointLabel
import ru.profstroyservices.armdriver.ui.components.pointShortLabel
import ru.profstroyservices.armdriver.ui.theme.statusActiveColor
import ru.profstroyservices.armdriver.ui.theme.statusActiveContainer
import java.io.File

// Основное действие крупнее обычной кнопки: по нему бьют в перчатках и в
// тряске, промах здесь стоит лишнего события в 1С.
private val PrimaryActionHeight = 64.dp
private val SecondaryActionHeight = 56.dp
private val CompletedGreen = Color(0xFF2E7D32)

// Совпадает с TRIP_UNDO_WINDOW_MILLIS в очереди: в момент показа отмена
// ещё возможна, событие ещё не отправлено.
private const val FeedbackAutoDismissMillis = 5_000L

private val actionLabels = mapOf(
    EventTypes.PRIBYL_NA_POGRUZKU to "Прибыл на погрузку",
    EventTypes.ZAGRUZILSYA_V_PUT to "Загрузился, в пути",
    EventTypes.PRIBYL_NA_RAZGRUZKU to "Прибыл на разгрузку",
    EventTypes.RAZGRUZILSYA to "Разгрузился"
)

// Во вкладке «Мои рейсы» всегда только текущая разнарядка (см.
// AssignmentsGate), поэтому стрелки назад тут нет.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoadmapScreen(
    onOpenAssignment: (String) -> Unit,
    onOpenRoadmap: (String) -> Unit,
    viewModel: RoadmapViewModel = hiltViewModel(),
    photoViewModel: AssignmentPhotoViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val completedPhotos by photoViewModel.completed.collectAsState()
    var expandedTripId by remember { mutableStateOf<String?>(null) }
    var failureDraft by rememberSaveable(stateSaver = FailureDraftSaver) { mutableStateOf<FailureDraft?>(null) }
    var unloadCommentTripId by rememberSaveable { mutableStateOf<String?>(null) }
    var unloadComment by rememberSaveable { mutableStateOf("") }
    var dismissedReackVersion by rememberSaveable { mutableStateOf<Int?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refreshFromNetwork() }

    val snackbarHostState = remember { SnackbarHostState() }
    val haptics = LocalHapticFeedback.current

    // Съёмка отказа идёт в отдельном окне камеры; состояние переживает
    // пересоздание экрана.
    var session by rememberSaveable(stateSaver = PhotoSessionSaver) { mutableStateOf<PhotoSession?>(null) }
    // Обновление приложения не должно закрывать камеру со снимками отказа.
    val photoInProgress = session != null || failureDraft != null || unloadCommentTripId != null
    DisposableEffect(photoInProgress) {
        val release = if (photoInProgress) viewModel.holdUpdates() else null
        onDispose { release?.invoke() }
    }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }
    val photoLauncher = rememberLauncherForActivityResult(CapturePhotos()) { result ->
        val current = session
        if (current == null) {
            result.photos.forEach { File(it.path).delete() }
            return@rememberLauncherForActivityResult
        }
        val merged = current.photos + result.photos
        if (current.eventType == EventTypes.SRYV) {
            session = null
            if (failureDraft?.tripId == current.tripId) failureDraft = failureDraft?.copy(photos = merged)
            else merged.forEach { File(it.path).delete() }
        } else {
            session = null
            merged.forEach { File(it.path).delete() }
        }
    }
    val requestCamera = rememberCameraAccess(onDenied = {
        cameraDenied = true
        session = null
    })
    fun launchCamera() {
        requestCamera {
            cameraDenied = false
            photoLauncher.launch(PhotoCaptureRequest(EventTypes.SRYV, 0, photoViewModel.assignmentId))
        }
    }

    val content = (uiState as? RoadmapUiState.Content)?.state
    val activeTripId = content?.activeTrip?.trip?.id
    // Активный рейс раскрыт сам: закрыл предыдущий — следующий открылся.
    LaunchedEffect(activeTripId) { expandedTripId = activeTripId }

    LaunchedEffect(Unit) {
        viewModel.feedback.collect { feedback ->
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            // showSnackbar с actionLabel по умолчанию держит уведомление
            // бесконечно — а нужно ровно столько, сколько окно отмены.
            val autoDismiss = launch {
                delay(FeedbackAutoDismissMillis)
                snackbarHostState.currentSnackbarData?.dismiss()
            }
            val result = snackbarHostState.showSnackbar(
                message = feedback.text,
                actionLabel = feedback.undoEventId?.let { "Отменить" },
                withDismissAction = false,
                duration = SnackbarDuration.Indefinite
            )
            autoDismiss.cancel()
            if (result == SnackbarResult.ActionPerformed) {
                feedback.undoEventId?.let(viewModel::onUndo)
            }
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(content?.let { "Разнарядка № ${it.label}" } ?: "") }) },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when (val state = uiState) {
                is RoadmapUiState.Loading -> Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) { CircularProgressIndicator() }

                is RoadmapUiState.Error -> Text(
                    text = state.message,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(20.dp)
                )

                is RoadmapUiState.Content -> if (state.state.assignment.isReadOnly) {
                    Text(
                        text = "Разнарядка доступна для просмотра на вкладке «Разнарядка».",
                        modifier = Modifier.padding(20.dp)
                    )
                } else RoadmapList(
                    state = state.state,
                    otherWork = state.otherWork,
                    onOpenRoadmap = onOpenRoadmap,
                    onWorkAction = viewModel::onWorkAction,
                    onOpenAssignment = onOpenAssignment,
                    keysPhotoDone = PhotoKind.VEHICLE_KEYS in completedPhotos,
                    photoViewModel = photoViewModel,
                    expandedTripId = expandedTripId,
                    onToggle = { tripId -> expandedTripId = if (expandedTripId == tripId) null else tripId },
                    onAction = { trip, type ->
                        if (type == EventTypes.RAZGRUZILSYA) {
                            unloadCommentTripId = trip.id
                            unloadComment = ""
                        } else {
                            viewModel.onTripAction(trip, type)
                        }
                    },
                    onStepBack = viewModel::onStepBack,
                    onFailure = { failureDraft = FailureDraft(it) }
                )
            }
        }
    }

    val reackState = content?.takeIf {
        it.needsReacknowledge && it.assignment.version != dismissedReackVersion &&
            !photoInProgress && failureDraft == null
    }
    if (reackState != null) {
        AlertDialog(
            onDismissRequest = { dismissedReackVersion = reackState.assignment.version },
            title = { Text("Маршрут изменён") },
            text = { Text("Проверьте новый маршрут и нажмите «Ознакомлен» на вкладке «Разнарядка». Уже отмеченные этапы сохранятся.") },
            confirmButton = {
                Button(
                    onClick = {
                        dismissedReackVersion = reackState.assignment.version
                        onOpenAssignment(reackState.id)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.onError,
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) { Text("Открыть разнарядку") }
            },
            dismissButton = {
                TextButton(onClick = { dismissedReackVersion = reackState.assignment.version }) {
                    Text("Позже", color = MaterialTheme.colorScheme.onError)
                }
            },
            containerColor = MaterialTheme.colorScheme.error,
            titleContentColor = MaterialTheme.colorScheme.onError,
            textContentColor = MaterialTheme.colorScheme.onError
        )
    }

    val draft = failureDraft
    if (draft != null && session == null) {
        val clientRefusal = content?.trips?.firstOrNull { it.trip.id == draft.tripId }?.isClientRefusalAvailable == true
        TripFailureDialog(
            draft = draft,
            clientRefusal = clientRefusal,
            cameraDenied = cameraDenied,
            onChange = { failureDraft = it },
            onDismiss = {
                draft.photos.forEach { File(it.path).delete() }
                failureDraft = null
            },
            onCapture = {
                session = PhotoSession(draft.tripId, EventTypes.SRYV, draft.photos)
                launchCamera()
            },
            onConfirm = {
                failureDraft = null
                viewModel.onTripFailure(draft.tripId, draft.reason, draft.comment, draft.reasonCode, draft.photos)
            }
        )
    }

    unloadCommentTripId?.let { tripId ->
        AlertDialog(
            onDismissRequest = { unloadCommentTripId = null },
            title = { Text("Разгрузка") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Если клиент принял только часть груза, укажите в комментарии, сколько не приняли.")
                    OutlinedTextField(
                        value = unloadComment,
                        onValueChange = { unloadComment = it.take(500) },
                        label = { Text("Комментарий (необязательно)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.onTripAction(tripId, EventTypes.RAZGRUZILSYA, unloadComment.trim())
                    unloadCommentTripId = null
                }) { Text("Продолжить") }
            },
            dismissButton = { TextButton(onClick = { unloadCommentTripId = null }) { Text("Отмена") } }
        )
    }

}

private data class PhotoSession(val tripId: String, val eventType: String, val photos: List<CapturedPhoto>, val comment: String = "")

private data class FailureDraft(
    val tripId: String,
    val reason: String = "",
    val comment: String = "",
    val reasonCode: String? = null,
    val photos: List<CapturedPhoto> = emptyList()
)

private val FailureDraftSaver = Saver<FailureDraft?, ArrayList<String>>(
    save = { draft -> draft?.let {
        arrayListOf(it.tripId, it.reason, it.comment, it.reasonCode.orEmpty()).apply {
            it.photos.forEach { photo -> add(photo.kind.code); add(photo.path) }
        }
    } },
    restore = { saved -> FailureDraft(
        saved[0], saved[1], saved[2], saved[3].ifBlank { null },
        saved.drop(4).chunked(2).mapNotNull { (code, path) ->
            PhotoKind.fromCode(code)?.let { CapturedPhoto(it, path) }
        }
    ) }
)

private val PhotoSessionSaver = Saver<PhotoSession?, ArrayList<String>>(
    save = { session ->
        session?.let {
            arrayListOf(it.tripId, it.eventType, it.comment).apply { it.photos.forEach { photo -> add(photo.kind.code); add(photo.path) } }
        }
    },
    restore = { saved ->
        val hasComment = saved.size >= 3 && (saved.size - 3) % 2 == 0
        PhotoSession(
            tripId = saved[0],
            eventType = saved[1],
            comment = if (hasComment) saved[2] else "",
            photos = saved.drop(if (hasComment) 3 else 2).chunked(2).mapNotNull { (code, path) ->
                PhotoKind.fromCode(code)?.let { CapturedPhoto(it, path) }
            }
        )
    }
)

@Composable
private fun RoadmapList(
    state: AssignmentState,
    otherWork: List<AssignmentState>,
    onOpenRoadmap: (String) -> Unit,
    onWorkAction: () -> Unit,
    onOpenAssignment: (String) -> Unit,
    keysPhotoDone: Boolean,
    photoViewModel: AssignmentPhotoViewModel,
    expandedTripId: String?,
    onToggle: (String) -> Unit,
    onAction: (TripDto, String) -> Unit,
    onStepBack: (TripDto) -> Unit,
    onFailure: (String) -> Unit
) {
    val banner = when {
        state.hasWorkIntervals && !state.assignment.shiftClosed && !state.replaced && !state.cancelledByDispatcher && state.assignment.workState != WORK_COMPLETE -> null
        state.phase == AssignmentPhase.REPLACED ->
            "Разнарядка заменена. Рейсы здесь больше не отмечаются. Если вам назначили новую разнарядку, откройте её в списке."
        state.cancelledByDispatcher && state.phase == AssignmentPhase.IN_SHIFT ->
            "Разнарядка отменена диспетчером. Дождитесь закрытия смены в 1С после осмотра медика."
        state.cancelledByDispatcher -> "Разнарядка отменена диспетчером."
        state.phase == AssignmentPhase.FINISHED -> when {
            state.assignment.shiftClosed -> "Смена закрыта"
            state.assignment.keysAccepted -> "Ключи сданы, ожидайте подтверждения медика и закрытия смены в 1С"
            else -> "Сдайте ключи механику и пройдите осмотр у медика. Смену закроет 1С"
        }
        state.phase != AssignmentPhase.IN_SHIFT ->
            "Смена не начата. Отметить рейс можно после «Начать смену» на вкладке «Разнарядка»."
        state.assignment.shiftStarted && state.assignment.basis != null && !state.assignment.keysIssued ->
            "Смена продолжается по новой разнарядке. Дождитесь выдачи ключей от новой машины."
        state.needsReacknowledge ->
            "Маршрут изменён. Откройте разнарядку и нажмите «Ознакомлен»."
        state.trips.any { it.returnedAfterFailure && !it.isResolved } ->
            "Рейс возвращён с новым адресом разгрузки. Проверьте адрес и выберите рейс в списке."
        state.allTripsResolved -> if (state.assignment.keysAccepted) {
            "Рейсы завершены. Пройдите осмотр у медика. Смену закроет 1С."
        } else {
            "Рейсы завершены. Сдайте ключи механику и пройдите осмотр у медика. Смену закроет 1С."
        }
        else -> null
    }
    val lockedHint = when {
        state.canMarkTrips -> null
        state.workTransitionPending -> "Ожидает подтверждения 1С и обновления разнарядок."
        state.hasWorkIntervals -> "Отметки доступны в активном рабочем интервале этой машины."
        state.phase == AssignmentPhase.REPLACED -> "Разнарядка заменена — отмечать этапы здесь нельзя."
        state.phase == AssignmentPhase.FINISHED -> "Смена закончена — отмечать этапы больше нельзя."
        state.assignment.shiftStarted && !state.assignment.keysIssued -> "Дождитесь выдачи ключей от новой машины."
        state.cancelledByDispatcher -> "Разнарядка отменена — отмечать этапы нельзя."
        else -> "Начните смену, чтобы отмечать этапы этого рейса."
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (state.hasWorkIntervals) {
            item(key = "work_action") {
                WorkIntervalControls(state, keysPhotoDone, onWorkAction)
            }
            if (!state.assignment.shiftClosed && !state.replaced && !state.cancelledByDispatcher &&
                (state.phase == AssignmentPhase.NEW || state.needsReacknowledge)) {
                item(key = "open_assignment") {
                    TextButton(onClick = { onOpenAssignment(state.id) }) { Text("Открыть разнарядку для ознакомления") }
                }
            }
        }
        otherWork.forEach { other ->
            item(key = "other-work-${other.id}") {
                OutlinedButton(onClick = { onOpenRoadmap(other.id) }, modifier = Modifier.fillMaxWidth()) {
                    Text("№ ${other.label} · ${other.assignment.vehicle.plate ?: other.assignment.vehicle.name.orEmpty()} · ${workStatusLabel(other).orEmpty()}")
                }
            }
        }
        banner?.let { text ->
            item(key = "banner") {
                Text(text = text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
        if (state.assignment.keysIssued && !state.assignment.shiftClosed && !keysPhotoDone &&
            state.phase != AssignmentPhase.REPLACED && !state.cancelledByDispatcher) {
            item(key = "vehicle_keys_photo") {
                AssignmentPhotoControls(PhotoKind.VEHICLE_KEYS, viewModel = photoViewModel)
            }
        }
        if (!state.assignment.shiftClosed && (state.assignment.workState == WORK_COMPLETE ||
            !state.hasWorkIntervals && state.allTripsResolved && keysPhotoDone && state.phase == AssignmentPhase.IN_SHIFT)) {
            item(key = "vehicle_medic_photo") {
                AssignmentPhotoControls(PhotoKind.VEHICLE_MEDIC, viewModel = photoViewModel)
            }
        }
        val intervals = state.assignment.workIntervals
        val groups = state.trips.groupBy { it.trip.workIntervalId?.lowercase() }
        val ordered = intervals.map { it.id.lowercase() } + groups.keys.filter { id ->
            intervals.none { it.id.equals(id, ignoreCase = true) }
        }
        for (intervalId in ordered) {
            val interval = intervals.firstOrNull { it.id.equals(intervalId, ignoreCase = true) }
            if (interval != null) {
                item(key = "interval-${interval.id}") {
                    Text(listOf("Интервал", interval.planLabel(), interval.state).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.titleSmall)
                }
            }
            items(groups[intervalId].orEmpty(), key = { it.trip.id }) { progress ->
                val selectedReturned = state.belongsToActiveInterval(progress.trip) && progress.returnedAfterFailure && progress.trip.id == expandedTripId
                TripRow(
                    state = progress,
                    isActive = selectedReturned ||
                        (progress.trip.id == state.activeTrip?.trip?.id &&
                            state.trips.none { it.returnedAfterFailure && it.trip.id == expandedTripId && !it.isResolved && state.belongsToActiveInterval(it.trip) }),
                    unloadChanged = progress.trip.id in state.changedUnloadTripIds,
                    lockedHint = lockedHint ?: "Этот рейс относится к другому рабочему интервалу".takeUnless { state.belongsToActiveInterval(progress.trip) },
                    stageLockedHint = if (!keysPhotoDone) "Сначала сфотографируйте машину с четырёх сторон после выдачи ключей." else null,
                    expanded = progress.trip.id == expandedTripId,
                    onToggle = { onToggle(progress.trip.id) },
                    onAction = { type -> onAction(progress.trip, type) },
                    onStepBack = { onStepBack(progress.trip) },
                    onFailure = { onFailure(progress.trip.id) }
                )
            }
        }
        if (!state.assignment.shiftClosed && state.phase != AssignmentPhase.REPLACED) {
            item(key = "dispatcher") {
                CallDispatcherButton(text = "Проблема с рейсом — позвонить диспетчеру")
            }
        }
    }
}

@Composable
private fun TripFailureDialog(
    draft: FailureDraft,
    clientRefusal: Boolean,
    cameraDenied: Boolean,
    onChange: (FailureDraft) -> Unit,
    onDismiss: () -> Unit,
    onCapture: () -> Unit,
    onConfirm: () -> Unit
) {
    val choices = listOf("Поломка машины", "Нет подъезда", "Груз не помещается", "Другое")
    val refusalChoices = listOf(
        "КлиентНеГотов" to "Клиент не готов принять (время не согласовано)",
        "Качество" to "Претензия к качеству",
        "Прочее" to "Другая причина"
    )
    val canConfirm = draft.reason.isNotBlank() && (!clientRefusal || draft.reasonCode != null) &&
        (draft.reasonCode != "Прочее" || draft.comment.isNotBlank()) &&
        (draft.reasonCode != "Качество" || draft.photos.any { it.kind == PhotoKind.CARGO })
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (clientRefusal) "Клиент не принял груз" else "Не могу выполнить рейс") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(if (clientRefusal) "Выберите причину отказа. Рейс останется невыполненным до решения диспетчера." else "Выберите причину или напишите свою. Рейс останется в списке как невыполненный.")
                if (clientRefusal) refusalChoices.forEach { (code, label) ->
                    TextButton(onClick = {
                        onChange(draft.copy(reasonCode = code, reason = if (code == "Прочее") "" else "Клиент не принимает: $label"))
                    }) { Text((if (draft.reasonCode == code) "✓ " else "") + label) }
                } else choices.forEach { choice ->
                    TextButton(onClick = { onChange(draft.copy(reason = if (choice == "Другое") "" else choice)) }) { Text(choice) }
                }
                OutlinedTextField(
                    value = draft.reason,
                    onValueChange = { onChange(draft.copy(reason = it.take(200))) },
                    label = { Text("Причина (обязательно)") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = draft.comment,
                    onValueChange = { onChange(draft.copy(comment = it.take(500))) },
                    label = { Text(if (draft.reasonCode == "Прочее") "Комментарий диспетчеру (обязательно)" else "Комментарий диспетчеру") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (clientRefusal && draft.reasonCode != null) {
                    if (cameraDenied) Text("Нет доступа к камере. Разрешите её в настройках телефона.", color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = onCapture) { Text("Сфотографировать груз${if (draft.photos.isEmpty()) "" else " · ${draft.photos.size}"}") }
                    if (draft.reasonCode == "Качество") Text("При претензии к качеству нужно хотя бы одно фото груза.")
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = canConfirm) { Text("Подтвердить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
private fun TripRow(
    state: TripProgress,
    isActive: Boolean,
    unloadChanged: Boolean,
    // Не null — отмечать этапы сейчас нельзя (смена не начата, закончена
    // или разнарядка отменена).
    lockedHint: String?,
    stageLockedHint: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
    onAction: (String) -> Unit,
    onStepBack: () -> Unit,
    onFailure: () -> Unit
) {
    val activeColor = statusActiveColor()

    Card(
        onClick = onToggle,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) statusActiveContainer() else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(
            width = if (isActive) 2.dp else 1.dp,
            color = if (isActive) activeColor else MaterialTheme.colorScheme.outline
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CollapsedHeader(state = state, isActive = isActive)
            DriverTripComment(state.trip.driverComment)
            if (unloadChanged) {
                Text(
                    text = if (state.trip.returnToDepot == true) "Возврат на завод: ${pointLabel(state.trip.unloadPoint)}"
                        else if (state.returnedAfterFailure) "Рейс возвращён: новый адрес ${pointLabel(state.trip.unloadPoint)}"
                        else "Изменён адрес разгрузки: ${pointLabel(state.trip.unloadPoint)}",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold
                )
            }
            if (state.trip.returnToDepot == true && !unloadChanged) {
                Text("Возврат на завод: ${pointLabel(state.trip.unloadPoint)}", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
            }
            state.trip.trailer.plate?.takeIf { it.isNotBlank() }?.let {
                LabeledField(label = "Прицеп", value = it)
            }
            state.trip.cargo.let { cargo ->
                CargoDetails(cargo.positions, cargo.weight, cargo.volume, cargo.composition)
            }
            if (state.cargoInVehicle) {
                Text("Груз в машине", color = activeColor, fontWeight = FontWeight.SemiBold)
            }

            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                ExpandedDetails(
                    state = state,
                    isActive = isActive,
                    lockedHint = lockedHint,
                    stageLockedHint = stageLockedHint,
                    onAction = onAction,
                    onStepBack = onStepBack,
                    onFailure = onFailure
                )
            }
        }
    }
}

@Composable
private fun CollapsedHeader(state: TripProgress, isActive: Boolean) {
    val trip = state.trip
    val activeColor = statusActiveColor()
    val failed = state.isCancelled || state.isFailed || state.isFailurePending || state.isInactive

    Row(verticalAlignment = Alignment.CenterVertically) {
        // Точка маршрута: выполненный — галочка, снятый — крестик, активный —
        // номер на зелёном, впереди — номер на сером. Рядом всегда статус словом.
        Surface(
            shape = CircleShape,
            color = when {
                state.isCompleted || isActive -> activeColor
                failed -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.outline
            },
            contentColor = if (state.isCompleted || failed || isActive) Color.White else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                when {
                    state.isCompleted -> Icon(Icons.Filled.Check, contentDescription = "Выполнен")
                    failed -> Icon(Icons.Filled.Close, contentDescription = "Снят")
                    else -> Text(text = trip.order.toString(), style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        Column(modifier = Modifier.padding(start = 14.dp).weight(1f)) {
            Text(
                text = "${pointShortLabel(trip.loadPoint)} → ${pointShortLabel(trip.unloadPoint)}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = tripStatusLabel(state, isActive),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = tripStatusColor(state, isActive, activeColor)
                )
                planTimeLabel(trip)?.let { plan ->
                    Text(text = " · $plan", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ExpandedDetails(
    state: TripProgress,
    isActive: Boolean,
    lockedHint: String?,
    stageLockedHint: String?,
    onAction: (String) -> Unit,
    onStepBack: () -> Unit,
    onFailure: () -> Unit
) {
    val trip = state.trip

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LabeledField(label = "Погрузка", value = pointLabel(trip.loadPoint), onClick = navigateAction(trip.loadPoint))
        LabeledField(label = "Разгрузка", value = pointLabel(trip.unloadPoint), onClick = navigateAction(trip.unloadPoint))
        trip.customer?.takeIf { it.isNotBlank() }?.let { LabeledField(label = "Заказчик", value = it) }
        trip.stages?.let { stages ->
            listOf(
                "Прибыл на погрузку" to stages.arrivedLoad,
                "Загрузился" to stages.loaded,
                "Прибыл на разгрузку" to stages.arrivedUnload,
                "Разгрузился" to stages.unloaded
            ).forEach { (label, time) ->
                if (!time.isNullOrBlank()) LabeledField(label = label, value = formatEventDateTime(time))
            }
        }
        TripContacts(trip.contacts)
    }

    when {
        // Снят диспетчером — даже если по нему уже были отметки (так 1С
        // снимает незавершённые рейсы при замене экипажа).
        state.isCancelled -> {
            Text(text = "Рейс отменён" + (trip.cancelReason?.let { ": $it" } ?: ""), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
            return
        }
        state.isCompleted -> {
            Text(text = "Рейс выполнен", color = CompletedGreen, fontWeight = FontWeight.SemiBold)
            return
        }
        state.isFailed -> {
            Text(text = "Не выполнена" + (trip.cancelReason?.let { ": $it" } ?: ""), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
            return
        }
        state.isFailurePending -> {
            Text("Отказ записан, ожидает отправки", color = MaterialTheme.colorScheme.error)
            return
        }
        state.isInactive -> {
            Text(text = "Рейс неактивен: ${trip.status}", color = MaterialTheme.colorScheme.error)
            return
        }
    }

    if (lockedHint != null) {
        Text(text = lockedHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }

    // Рейсы всегда видны и открываются по тапу (решение автора — водитель
    // должен видеть весь маршрут), но кнопка этапа — только у активного:
    // nextAction сам по себе не знает про соседние рейсы, до этого фикса
    // «Прибыл на погрузку» у второго рейса было можно нажать, не закрыв
    // первый.
    OutlinedButton(onClick = onFailure, modifier = Modifier.fillMaxWidth().height(SecondaryActionHeight)) {
        Text("Не могу выполнить рейс", style = MaterialTheme.typography.labelLarge)
    }
    if (stageLockedHint != null) {
        Text(stageLockedHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        return
    }
    if (!isActive) {
        Text(
            text = "Рейс станет доступен, когда закроется текущий.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }

    state.nextAction?.let { next ->
        Button(
            onClick = { onAction(next) },
            modifier = Modifier.fillMaxWidth().height(PrimaryActionHeight),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
        ) {
            Text(actionLabels.getValue(next), style = MaterialTheme.typography.labelLarge)
        }
    }

    // Случайный лишний тап мог продвинуть рейс дальше, чем нужно. «Отмена»
    // откатывает последний шаг (пока он не ушёл в 1С) и остаётся в
    // «Истории» с пометкой, а не пропадает бесследно.
    if (state.doneTypes.isNotEmpty()) {
        OutlinedButton(onClick = onStepBack, modifier = Modifier.fillMaxWidth().height(SecondaryActionHeight)) {
            Text("Отмена", style = MaterialTheme.typography.labelLarge)
        }
    }
}

// Общий geo: intent без привязки к приложению — в контракте с 1С только
// текстовый адрес, а geo:...?q= понимают и Яндекс.Карты, и 2ГИС, и Google
// Maps. Если навигаторов несколько, Android сам покажет выбор.
@Composable
private fun navigateAction(point: PointDto): (() -> Unit)? {
    val context = LocalContext.current
    val address = firstNotBlank(point.address, point.name) ?: return null
    return {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(address)}"))
        runCatching { context.startActivity(intent) }
    }
}

private fun planTimeLabel(trip: TripDto): String? {
    val load = formatTime(trip.planLoad)
    val unload = formatTime(trip.planUnload)
    return when {
        load != null && unload != null -> "$load — $unload"
        load != null -> load
        unload != null -> unload
        else -> null
    }
}

private fun tripStatusLabel(state: TripProgress, isActive: Boolean): String = when {
    state.isCancelled -> "снят"
    state.isFailed -> "сорван"
    state.isFailurePending -> "ожидает отправки"
    state.isInactive -> "неактивен"
    state.isCompleted -> "выполнен"
    isActive -> "сейчас"
    else -> "ожидает"
}

@Composable
private fun tripStatusColor(state: TripProgress, isActive: Boolean, activeColor: Color): Color = when {
    state.isCancelled || state.isFailed || state.isFailurePending || state.isInactive -> MaterialTheme.colorScheme.error
    state.isCompleted -> CompletedGreen
    isActive -> activeColor
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
