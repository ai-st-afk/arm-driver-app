package ru.profstroyservices.armdriver.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import ru.profstroyservices.armdriver.data.db.PendingEventDao
import ru.profstroyservices.armdriver.data.db.PendingEventEntity
import ru.profstroyservices.armdriver.data.db.toEventRequest
import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal
import ru.profstroyservices.armdriver.data.location.GeoTagProvider
import ru.profstroyservices.armdriver.data.network.EventsRequest
import ru.profstroyservices.armdriver.data.network.GatewayApi
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal const val TRIP_UNDO_WINDOW_MILLIS = 5_000L

@Singleton
class EventQueueRepository @Inject constructor(
    private val dao: PendingEventDao,
    private val api: GatewayApi,
    private val geoTagProvider: GeoTagProvider,
    private val diagnostics: DiagnosticJournal? = null
) {
    private val queueLock = Mutex()

    fun observeForAssignment(assignmentId: String): Flow<List<PendingEventEntity>> =
        dao.observeForAssignment(assignmentId)

    fun observeUnsentCount(): Flow<Int> = dao.observeUnsentCount()

    // Для таба «История» — полный локальный лог, включая уже отправленные
    // события (sent=1 не удаляется, см. markSent).
    fun observeAll(): Flow<List<PendingEventEntity>> = dao.observeAll()

    fun observeLastRejected(): Flow<PendingEventEntity?> = dao.observeLastRejected()

    suspend fun resetRejections() = queueLock.withLock { dao.resetRejections() }

    // GUID генерируется на телефоне в момент события (инвариант из AGENTS.md),
    // не при последующей отправке. Повторный вызов для уже записанного
    // события (assignmentId+type+tripId) не создаёт второй GUID.
    // Возвращает id созданного события или null, если такое уже записано —
    // по нему потом можно отменить действие, пока оно не ушло.
    suspend fun enqueue(
        type: String,
        driverId: String,
        assignmentId: String,
        assignmentVersion: Int,
        tripId: String? = null,
        slotId: String? = null,
        comment: String = "",
        reason: String? = null,
        reasonCode: String? = null,
        occurredAt: String = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        workIntervalId: String? = null
    ): String? = queueLock.withLock {
        val blockedByTransition = (workIntervalId != null || tripId != null || type == EventTypes.NACHALO_SMENY) &&
            dao.getPendingWork(driverId).isNotEmpty()
        if (blockedByTransition) return@withLock null
        val duplicate = when {
            workIntervalId != null -> dao.existsWorkAction(assignmentId, type, workIntervalId, assignmentVersion)
            type == EventTypes.OZNAKOMLENIE -> dao.existsForVersion(assignmentId, type, assignmentVersion)
            tripId != null && (type == EventTypes.SRYV || type == EventTypes.PRIBYL_NA_RAZGRUZKU) ->
                dao.existsForTripVersion(assignmentId, type, tripId, assignmentVersion)
            else -> dao.exists(assignmentId, type, tripId)
        }
        if (duplicate) {
            diagnostics?.note("event.duplicate", "assignment_id" to assignmentId, "trip_id" to tripId, "kind" to type)
            return@withLock null
        }
        val id = UUID.randomUUID().toString()
        // Геометка необязательна; её получение ограничено одной секундой,
        // чтобы отсутствие сети/GMS не задержало локальную запись факта.
        val geoFix = geoTagProvider.lastKnownFix(id)
        dao.insert(
            PendingEventEntity(
                id = id,
                type = type,
                driverId = driverId,
                assignmentId = assignmentId,
                tripId = tripId,
                slotId = slotId,
                workIntervalId = workIntervalId,
                time = occurredAt,
                comment = comment,
                reason = reason,
                reasonCode = reasonCode,
                assignmentVersion = assignmentVersion,
                latitude = geoFix?.latitude,
                longitude = geoFix?.longitude,
                locationAccuracy = geoFix?.accuracy,
                locationFixTime = geoFix?.fixTime,
                sendNotBefore = if (type in EventTypes.TRIP_CYCLE) {
                    System.currentTimeMillis() + TRIP_UNDO_WINDOW_MILLIS
                } else null
            )
        )
        diagnostics?.note("event.queued", "assignment_id" to assignmentId, "trip_id" to tripId,
            "event_id" to id, "kind" to type, "version" to assignmentVersion, "has_geo" to (geoFix != null))
        id
    }

    // Кнопка «Отмена» — общий путь и для быстрого отката в снекбаре сразу
    // после нажатия, и для явной отмены шага рейса позже. Событие не
    // удаляется (см. PendingEventEntity.cancelled) — остаётся видно в
    // «Истории» с пометкой «отменено». Возвращает false, если событие уже
    // отправлено в 1С — тогда отменять локально нечего, это уже факт.
    suspend fun cancelPending(id: String): Boolean = queueLock.withLock {
        val cancelled = dao.markCancelled(id) > 0
        diagnostics?.note("event.cancel", "event_id" to id, "confirmed" to cancelled)
        cancelled
    }

    // То же самое, но по типу шага и рейсу — когда конкретный id события
    // уже не под рукой (кнопка «Отмена» открыта позже, не сразу после тапа).
    // Возвращает GUID отменённого события — по нему снимаются и его фото.
    suspend fun cancelStep(assignmentId: String, tripId: String, type: String): String? {
        val event = dao.findUnsent(assignmentId, tripId, type) ?: return null
        return event.id.takeIf { cancelPending(it) }
    }

    // Инвариант 2 из AGENTS.md: помечаем отправленными только accepted:true,
    // поштучно. Если весь запрос упал (сети нет, gateway недоступен, ONE_C
    // не настроен — 503) — исключение просто уходит наверх, очередь
    // остаётся как есть. Строку не удаляем даже при accepted:true (см.
    // markSent) — она всё ещё нужна для отображения прогресса на экране.
    suspend fun sendPending() {
        val unsent = queueLock.withLock {
            val now = System.currentTimeMillis()
            val ready = dao.getUnsent()
                .sortedBy { OffsetDateTime.parse(it.time).toInstant() }
                .takeWhile { it.sendNotBefore == null || it.sendNotBefore <= now }
            val attemptedAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            for (batch in ready.chunked(500)) {
                dao.markAttempted(batch.map { it.id }, attemptedAt)
            }
            ready
        }
        if (unsent.isEmpty()) return

        unsent.forEach { event ->
            diagnostics?.note("event.upload_started", "assignment_id" to event.assignmentId,
                "trip_id" to event.tripId, "event_id" to event.id, "kind" to event.type)
        }
        val response = try {
            api.sendEvents(EventsRequest(events = unsent.map { it.toEventRequest() }))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            unsent.forEach { event ->
                diagnostics?.note("event.upload_failed", "assignment_id" to event.assignmentId,
                    "event_id" to event.id, "kind" to event.type,
                    "exception" to error.javaClass.simpleName, "reason" to (error as? HttpException)?.let { "HTTP ${it.code()}" })
            }
            throw error
        }
        val confirmedAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val byId = unsent.associateBy { it.id }
        for (result in response.events) {
            val event = byId[result.id] ?: continue
            if (result.accepted) {
                dao.markSent(result.id, confirmedAt.takeIf { event.workIntervalId == null })
                val diagnostic = if (event.workIntervalId == null) "event.confirmed" else "event.buffered"
                diagnostics?.note(diagnostic, "event_id" to result.id)
            } else {
                // Причину отказа 1С присылает вместе с ответом — раньше мы её
                // выбрасывали, и водитель видел только счётчик «не отправлено».
                // Код в скобках — свой у шлюза (1С кода не даёт, только текст),
                // чтобы при жалобе можно было сослаться на конкретный код, а не
                // пересказывать текст своими словами.
                val reason = result.error ?: "1С не приняла событие"
                diagnostics?.note("event.rejected", "event_id" to result.id, "reason" to "one_c_rejected")
                dao.markRejected(result.id, "$reason (${result.code ?: "one_c_rejected"})")
            }
        }
    }
}
