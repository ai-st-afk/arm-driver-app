package ru.profstroyservices.armdriver.data.repository

import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal

import retrofit2.HttpException

import ru.profstroyservices.armdriver.data.db.CachedAssignmentDao
import ru.profstroyservices.armdriver.data.db.toAssignmentDto
import ru.profstroyservices.armdriver.data.db.toEntity
import ru.profstroyservices.armdriver.data.network.AssignmentDto
import ru.profstroyservices.armdriver.data.network.GatewayApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.profstroyservices.armdriver.data.db.CachedAssignmentEntity
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AssignmentRepository @Inject constructor(
    private val api: GatewayApi,
    private val cache: CachedAssignmentDao,
    private val diagnostics: DiagnosticJournal
) {
    private val mutationMutex = Mutex()

    // Пакет пишется одной транзакцией Room: экраны не пересчитываются
    // после каждой отдельной разнарядки. JSON обрабатывается вне UI-потока.
    suspend fun refreshList(driverId: String): Result<List<AssignmentDto>> = withContext(Dispatchers.Default) {
        mutationMutex.withLock {
            runCatching {
                val assignments = api.getAssignments(driverId).assignments
                val previous = cache.getAllForDriver(driverId).associateBy { it.id }
                val updatedAt = System.currentTimeMillis()
                val updates = assignments.mapNotNull {
                    updatedAssignment(it, previous[it.id], driverId, updatedAt)
                }
                if (updates.isNotEmpty()) cache.upsertAll(updates)
                updates.forEach { item ->
                    val assignment = item.toAssignmentDto()
                    diagnostics.note("assignment.cached", "assignment_id" to item.id,
                        "version" to item.version, "status" to assignment.status, "role" to assignment.viewerRole)
                }
                diagnostics.note("assignment.list_updated", "count" to assignments.size)
                assignments
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    suspend fun clearCache() = mutationMutex.withLock { cache.clearAll() }

    suspend fun getCachedList(driverId: String): List<AssignmentDto> = withContext(Dispatchers.Default) {
        cache.getAllForDriver(driverId).map { it.toAssignmentDto() }
    }

    suspend fun getCachedById(assignmentId: String): AssignmentDto? =
        cache.getById(assignmentId)?.toAssignmentDto()

    // Время последней применённой версии; повтор той же версии его не меняет.
    suspend fun getCachedUpdatedAt(assignmentId: String): Long? =
        cache.getById(assignmentId)?.updatedAt

    // Точечный рефреш одной уже известной разнарядки (открыта из кэша/списка,
    // нужны свежие данные) — без похода за списком целиком. Кэшируем под
    // водителем этого телефона, а не под <Водитель> из документа: если
    // разнарядку передали другому, шлюз отдаст её этому водителю как
    // отменённую, и она должна остаться у него видна, а не уехать в кэше
    // к чужому водителю.
    suspend fun getById(assignmentId: String, driverId: String): AssignmentDto = withContext(Dispatchers.Default) {
        mutationMutex.withLock {
            val previous = cache.getById(assignmentId)
            val assignment = try {
                api.getAssignment(assignmentId, driverId)
            } catch (error: HttpException) {
                if (error.code() == 403 && previous?.driverId == driverId && previous.toAssignmentDto().isReadOnly) {
                    cache.deleteForDriver(assignmentId, driverId)
                    diagnostics.note("assignment.revoked", "assignment_id" to assignmentId)
                }
                throw error
            }
            updatedAssignment(assignment, previous, driverId, System.currentTimeMillis())
                ?.let {
                    cache.upsert(it)
                    diagnostics.note("assignment.cached", "assignment_id" to it.id,
                        "version" to it.version, "status" to assignment.status, "role" to assignment.viewerRole)
                }
            assignment
        }
    }
}

internal fun updatedAssignment(
    assignment: AssignmentDto,
    previous: CachedAssignmentEntity?,
    driverId: String,
    updatedAt: Long
): CachedAssignmentEntity? {
    if (previous != null && previous.driverId == driverId) {
        if (assignment.version < previous.version) return null
        if (assignment.version == previous.version) {
            val cached = previous.toAssignmentDto()
            if ((cached.vehicleKeysPhotosConfirmed == assignment.vehicleKeysPhotosConfirmed &&
                    cached.vehicleMedicPhotosConfirmed == assignment.vehicleMedicPhotosConfirmed) ||
                cached.keysIssuedAt != assignment.keysIssuedAt || cached.driver.id != assignment.driver.id ||
                cached.viewerRole != assignment.viewerRole || cached.vehicle.id != assignment.vehicle.id) return null
            // Служебное подтверждение доставки меняется независимо от версии 1С.
            val json = cached.copy(
                vehicleKeysPhotosConfirmed = assignment.vehicleKeysPhotosConfirmed,
                vehicleMedicPhotosConfirmed = assignment.vehicleMedicPhotosConfirmed
            )
                .toEntity(driverId, previous.updatedAt).assignmentJson
            return previous.copy(assignmentJson = json)
        }
    }
    if (assignment.loadingTask != null) return assignment.toEntity(driverId, updatedAt)
    val freshIds = assignment.trips.map { it.id }.toSet()
    val vanished = previous?.toAssignmentDto()?.trips.orEmpty()
        .filter { it.id !in freshIds }
        .map { it.copy(status = STATUS_CANCELLED, driverComment = null) }
    val old = previous?.toAssignmentDto()
    val cancelledNow = assignment.trips.any { trip ->
        trip.status == STATUS_CANCELLED && old?.trips?.firstOrNull { it.id == trip.id }?.status != STATUS_CANCELLED
    }
    val routeChanged = old != null && old.copy(
        version = assignment.version,
        trainee = assignment.trainee,
        additionalDrivers = assignment.additionalDrivers,
        viewerRole = assignment.viewerRole,
        keysIssued = assignment.keysIssued,
        keysIssuedAt = assignment.keysIssuedAt,
        vehicleKeysPhotosConfirmed = assignment.vehicleKeysPhotosConfirmed,
        vehicleMedicPhotosConfirmed = assignment.vehicleMedicPhotosConfirmed,
        keysAccepted = assignment.keysAccepted,
        keysAcceptedAt = assignment.keysAcceptedAt,
        shiftClosed = assignment.shiftClosed,
        shiftClosedAt = assignment.shiftClosedAt,
        shiftStarted = assignment.shiftStarted,
        shiftStartedAt = assignment.shiftStartedAt,
        replacement = assignment.replacement,
        basis = assignment.basis,
        workState = assignment.workState,
        workAction = assignment.workAction,
        workIntervals = assignment.workIntervals,
        // Признаки смены и ссылки замены задаёт 1С: сами по себе они не
        // меняют маршрут и не требуют нового ознакомления.
        trips = old.trips.map { prior ->
            val incoming = assignment.trips.firstOrNull { it.id == prior.id }
            val withoutFacts = prior.copy(
                basisTripId = incoming?.basisTripId,
                stages = incoming?.stages,
                cargoInVehicle = incoming?.cargoInVehicle,
                nextStage = incoming?.nextStage,
                driverComment = incoming?.driverComment
            )
            if (incoming?.status == STATUS_FAILED) withoutFacts.copy(status = incoming.status, cancelReason = incoming.cancelReason)
            else if (prior.status == STATUS_FAILED && incoming?.status == STATUS_ASSIGNED && !incoming.stages?.unloaded.isNullOrBlank()) {
                // 1С решила оставить груз у клиента: разгрузка уже отмечена
                // самой 1С, нового действия и ознакомления нет (v1.5).
                withoutFacts.copy(status = incoming.status, cancelReason = incoming.cancelReason)
            }
            else withoutFacts
        }
    ) != assignment
    val ackRequired = when {
        old == null -> assignment.version
        cancelledNow || routeChanged -> assignment.version
        else -> previous.ackRequiredVersion.takeIf { it > 0 } ?: previous.version
    }
    val changedUnload = assignment.trips.filter { trip ->
        old?.trips?.firstOrNull { it.id == trip.id }?.unloadPoint?.let { it != trip.unloadPoint } == true
    }.map { it.id }
    val visibleUnloadChanges = (changedUnload + previous?.changedUnloadTripIds.orEmpty().split(','))
        .filter { id -> id.isNotBlank() && assignment.trips.any { it.id == id } }
        .distinct()
    return assignment.copy(trips = assignment.trips + vanished).toEntity(driverId, updatedAt).copy(
        ackRequiredVersion = ackRequired,
        changedUnloadTripIds = visibleUnloadChanges.joinToString(",")
    )
}
