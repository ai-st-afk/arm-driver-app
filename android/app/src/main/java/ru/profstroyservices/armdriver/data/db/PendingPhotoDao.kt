package ru.profstroyservices.armdriver.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingPhotoDao {

    @Insert
    suspend fun insert(photo: PendingPhotoEntity)

    @Insert
    suspend fun insertAll(photos: List<PendingPhotoEntity>)

    @Query("SELECT * FROM pending_photos WHERE uploaded = 0")
    suspend fun getPending(): List<PendingPhotoEntity>

    @Query("SELECT COUNT(*) FROM pending_photos WHERE uploaded = 0")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT filePath FROM pending_photos WHERE uploaded = 0")
    suspend fun getAllFilePaths(): List<String>

    @Query("""
        SELECT kind FROM pending_photos
        WHERE assignmentId = :assignmentId AND driverId = :driverId
          AND tripId = '' AND eventId IS NULL AND kind IN (:kinds) AND comment IN (:sides)
        GROUP BY kind HAVING COUNT(DISTINCT comment) = :sideCount
    """)
    fun observeCompleteVehiclePhotoKinds(
        assignmentId: String,
        driverId: String,
        kinds: List<String>,
        sides: List<String>,
        sideCount: Int
    ): Flow<List<String>>

    @Query("UPDATE pending_photos SET uploaded = 1, lastError = NULL WHERE id = :id")
    suspend fun markUploaded(id: String)

    @Query("SELECT * FROM pending_photos WHERE eventId = :eventId")
    suspend fun getByEvent(eventId: String): List<PendingPhotoEntity>

    @Query("DELETE FROM pending_photos WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE pending_photos SET lastError = :error WHERE id = :id")
    suspend fun markRejected(id: String, error: String)

    @Query("SELECT * FROM pending_photos WHERE uploaded = 0 AND lastError IS NOT NULL ORDER BY enqueuedAt DESC LIMIT 1")
    fun observeLastRejected(): Flow<PendingPhotoEntity?>
}
