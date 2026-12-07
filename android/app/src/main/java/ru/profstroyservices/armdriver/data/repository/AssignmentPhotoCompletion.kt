package ru.profstroyservices.armdriver.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import ru.profstroyservices.armdriver.data.db.PendingPhotoDao
import ru.profstroyservices.armdriver.data.db.CachedAssignmentDao
import ru.profstroyservices.armdriver.data.db.toAssignmentDto
import ru.profstroyservices.armdriver.data.settings.DriverSettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

private val completedPhotosKey = stringSetPreferencesKey("completed_assignment_photos")
internal val vehiclePhotoSides = listOf("Спереди", "Сзади", "Слева", "Справа")
internal val requiredVehiclePhotoKinds = setOf(PhotoKind.VEHICLE_KEYS, PhotoKind.VEHICLE_MEDIC)

// Комплект считается снятым с момента общей записи четырёх снимков в Room.
// После приёма 1С сохраняются только метаданные, сами файлы удаляются.
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class AssignmentPhotoCompletion @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val photos: PendingPhotoDao,
    private val assignments: CachedAssignmentDao,
    private val settings: DriverSettingsRepository
) {
    fun observe(assignmentId: String): Flow<Set<PhotoKind>> =
        settings.driverId.distinctUntilChanged().flatMapLatest { driverId ->
            if (driverId == null) return@flatMapLatest flowOf(emptySet())
            val stored = photos.observeCompleteVehiclePhotoKinds(
                assignmentId, driverId, requiredVehiclePhotoKinds.map { it.code }, vehiclePhotoSides, vehiclePhotoSides.size
            )
            val confirmed = assignments.observeForDriver(assignmentId, driverId)
                .map { row ->
                    val assignment = row?.toAssignmentDto()
                    buildSet {
                        if (assignment?.vehicleKeysPhotosConfirmed == true) add(PhotoKind.VEHICLE_KEYS)
                        if (assignment?.vehicleMedicPhotosConfirmed == true) add(PhotoKind.VEHICLE_MEDIC)
                    }
                }
            // Сохраняем совместимость с комплектами, отправленными предыдущей версией.
            combine(stored, dataStore.data.map { it[completedPhotosKey].orEmpty() }, confirmed) { kinds, legacy, delivered ->
                requiredVehiclePhotoKinds.filter {
                    it.code in kinds || "$assignmentId:${it.code}" in legacy || it in delivered
                }.toSet()
            }
        }.distinctUntilChanged()

    suspend fun isDone(assignmentId: String, kind: PhotoKind): Boolean = kind in observe(assignmentId).first()
}
