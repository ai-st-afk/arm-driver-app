package ru.profstroyservices.armdriver.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import ru.profstroyservices.armdriver.data.db.PendingEventDao
import ru.profstroyservices.armdriver.data.db.PendingEventEntity
import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal
import ru.profstroyservices.armdriver.data.network.GatewayApi
import ru.profstroyservices.armdriver.data.network.WorkDispatchVersionDto
import ru.profstroyservices.armdriver.data.settings.DriverSettingsRepository
import ru.profstroyservices.armdriver.data.update.AppUpdater
import java.time.LocalDate
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

const val WORK_WAITING = "ОжидаетНачала"
const val WORK_ACTIVE = "ВРаботе"
const val WORK_PAUSED = "Приостановлена"
const val WORK_COMPLETE = "РаботаЗавершена"

internal val PendingEventEntity.isWorkTransitionPending: Boolean get() =
    workIntervalId != null && !cancelled && lastError == null &&
        (!sent || confirmedAt == null || workResultVersions != null)

data class WorkTransition(val eventType: String, val title: String, val intervalId: String?, val blockedReason: String?)

fun AssignmentState.workTransition(today: LocalDate = LocalDate.now(DRIVER_TIME_ZONE)): WorkTransition? {
    if (assignment.isReadOnly || assignment.shiftClosed || replaced || cancelledByDispatcher) return null
    val action = assignment.workAction
    val (type, title, intervalId) = when (assignment.workState) {
        WORK_WAITING -> Triple(
            EventTypes.NACHALO_SMENY, "Начать работу",
            action?.intervalId ?: assignment.workIntervals.firstOrNull { it.state == "Запланирован" }?.id
        )
        WORK_ACTIVE -> Triple(EventTypes.PAUSE_WORK, "Приостановить работу", action?.intervalId)
        WORK_PAUSED -> Triple(EventTypes.RESUME_WORK, "Возобновить работу", action?.intervalId)
        else -> return null
    }
    val expectedKind = when (type) {
        EventTypes.PAUSE_WORK -> "Приостановить"
        EventTypes.RESUME_WORK -> "Возобновить"
        else -> "Начать"
    }
    val wrongInterval = when (type) {
        EventTypes.PAUSE_WORK -> !activeWorkIntervalId.equals(intervalId, ignoreCase = true)
        else -> assignment.workIntervals.none { it.id.equals(intervalId, ignoreCase = true) && it.state == "Запланирован" }
    }
    val unfinishedStartedTrip = type == EventTypes.PAUSE_WORK && trips.any { progress ->
        belongsToActiveInterval(progress.trip) && !progress.isResolved &&
            EventTypes.TRIP_CYCLE.any { it in progress.doneTypes }
    }
    val reason = when {
        workTransitionPending -> "Ожидает подтверждения 1С и обновления разнарядок"
        conflictingActiveWork -> "Ожидаем актуальные данные по обеим машинам"
        action != null && !action.allowed -> action.reason?.takeIf(String::isNotBlank) ?: "1С пока не разрешает это действие"
        unfinishedStartedTrip -> "Закончите начатую ездку"
        type != EventTypes.PAUSE_WORK && otherActiveWork -> "Сначала приостановите работу на другой машине"
        type != EventTypes.PAUSE_WORK && (phase == AssignmentPhase.NEW || needsReacknowledge) -> "Сначала ознакомьтесь с разнарядкой"
        type == EventTypes.NACHALO_SMENY && assignment.departureDay != today.toString() -> "Начать работу можно в дату выезда"
        type != EventTypes.PAUSE_WORK && !assignment.keysIssued -> "Ожидаем выдачу ключей от этой машины"
        intervalId == null || wrongInterval || action?.kind?.let { it != expectedKind } == true ->
            "Ожидаем данные рабочего интервала из 1С"
        else -> null
    }
    return WorkTransition(type, title, intervalId, reason)
}

@Singleton
class SendWorkTransition @Inject constructor(
    private val states: AssignmentStateRepository,
    private val settings: DriverSettingsRepository,
    private val eventQueue: EventQueueRepository,
    private val queue: QueueRepository,
    private val photoCompletion: AssignmentPhotoCompletion,
    private val updater: AppUpdater
) {
    suspend operator fun invoke(assignmentId: String, displayedVersion: Int, occurredAt: String) {
        val driverId = settings.driverId.first() ?: return
        val state = states.observeState(assignmentId).first() ?: return
        if (state.assignment.version != displayedVersion || !state.assignment.driver.id.equals(driverId, true)) return
        val transition = state.workTransition()?.takeIf { it.blockedReason == null } ?: return
        val intervalId = transition.intervalId ?: return
        if (transition.eventType != EventTypes.PAUSE_WORK &&
            (updater.blocksNewTrip() || !photoCompletion.isDone(state.id, PhotoKind.VEHICLE_KEYS))
        ) return
        eventQueue.enqueue(
            type = transition.eventType,
            driverId = driverId,
            assignmentId = state.id,
            assignmentVersion = state.assignment.version,
            workIntervalId = intervalId,
            occurredAt = occurredAt
        ) ?: return
        queue.flush()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class WorkTransitionMonitor @Inject constructor(
    private val api: GatewayApi,
    private val events: PendingEventDao,
    private val assignments: AssignmentRepository,
    private val settings: DriverSettingsRepository,
    private val diagnostics: DiagnosticJournal
) {
    private val versionsSerializer = ListSerializer(WorkDispatchVersionDto.serializer())

    suspend fun monitor() {
        combine(settings.driverId, events.observeAll()) { driverId, all ->
            driverId?.let { id ->
                all.filter { it.driverId == id && it.sent && it.isWorkTransitionPending }
            }.orEmpty()
        }.distinctUntilChanged().collectLatest { pending ->
            if (pending.isEmpty()) return@collectLatest
            while (true) {
                for (event in pending) {
                    try {
                        update(event)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        // Буфер 1С и доставка снимков независимы. Сетевой сбой оставляет действие в ожидании.
                        android.util.Log.d("WorkTransition", "Result pending for ${event.id}", error)
                    }
                }
                delay(3_000)
            }
        }
    }

    private suspend fun update(event: PendingEventEntity) {
        if (event.workResultVersions != null) {
            val versions = Json.decodeFromString(versionsSerializer, event.workResultVersions)
            val cached = assignments.getCachedList(event.driverId).associate { it.id.lowercase() to it.version }
            val missing = versions.filter { (cached[it.dispatchId.lowercase()] ?: 0) < it.version }
            for (version in missing) assignments.getById(version.dispatchId, event.driverId)
            val refreshed = assignments.getCachedList(event.driverId).associate { it.id.lowercase() to it.version }
            if (versions.all { (refreshed[it.dispatchId.lowercase()] ?: 0) >= it.version }) {
                events.markWorkSynchronized(event.id)
                diagnostics.note("work.synchronized", "event_id" to event.id, "assignment_id" to event.assignmentId)
            }
            return
        }
        val result = api.getWorkResult(event.id)
        if (!result.eventId.equals(event.id, ignoreCase = true) || result.eventType != event.type) return
        when (result.status) {
            "Применено" -> if (result.dispatchVersions.any { it.dispatchId.equals(event.assignmentId, ignoreCase = true) }) {
                events.markWorkApplied(
                    event.id, OffsetDateTime.now().toString(),
                    Json.encodeToString(versionsSerializer, result.dispatchVersions)
                )
                diagnostics.note("work.applied", "event_id" to event.id, "assignment_id" to event.assignmentId)
            }
            "Отклонено" -> result.error?.let { error ->
                events.markRejected(event.id, error.message.ifBlank { error.code })
                diagnostics.note("work.rejected", "event_id" to event.id, "assignment_id" to event.assignmentId,
                    "reason" to error.code)
            }
        }
    }
}
