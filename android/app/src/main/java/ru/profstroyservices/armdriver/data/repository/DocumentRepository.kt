package ru.profstroyservices.armdriver.data.repository

import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import ru.profstroyservices.armdriver.data.db.PendingPhotoDao
import ru.profstroyservices.armdriver.data.db.PendingPhotoEntity
import ru.profstroyservices.armdriver.data.network.GatewayApi
import ru.profstroyservices.armdriver.data.network.userMessage
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

// 1С просила сжимать перед отправкой: "для читаемой подписи на накладной
// достаточно 1-2 МБ", жёсткий лимит на их стороне — 5 МБ.
private const val MAX_PHOTO_BYTES = 1_500_000L
private const val MAX_PHOTO_DIMENSION = 2000
private const val ORPHAN_MIN_AGE_MILLIS = 24 * 60 * 60 * 1000L

@Singleton
class DocumentRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: GatewayApi,
    private val dao: PendingPhotoDao,
    private val diagnostics: DiagnosticJournal? = null
) {
    private val photosDir: File
        get() = File(context.filesDir, "photos").apply { mkdirs() }

    fun createCaptureFile(): File = File(photosDir, "${UUID.randomUUID()}.jpg")

    suspend fun copyFromGallery(uri: Uri): File = withContext(Dispatchers.IO) {
        val target = createCaptureFile()
        try {
            val source = context.contentResolver.openInputStream(uri) ?: error("Не удалось открыть фото из галереи")
            source.use { input -> target.outputStream().use(input::copyTo) }
            target
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    suspend fun enqueue(
        file: File,
        driverId: String,
        assignmentId: String,
        tripId: String,
        eventId: String,
        kind: PhotoKind
    ) {
        enqueueBatch(listOf(file to null), driverId, assignmentId, tripId, eventId, kind)
    }

    suspend fun enqueueAssignmentPhotos(
        photos: List<Pair<File, String?>>,
        driverId: String,
        assignmentId: String,
        kind: PhotoKind
    ) {
        require(kind in requiredVehiclePhotoKinds || kind == PhotoKind.FREE)
        if (kind in requiredVehiclePhotoKinds) {
            require(photos.size == vehiclePhotoSides.size && photos.map { it.second }.toSet() == vehiclePhotoSides.toSet())
        }
        enqueueBatch(photos, driverId, assignmentId, "", null, kind)
    }

    suspend fun enqueueTripPhotos(
        files: List<File>,
        driverId: String,
        assignmentId: String,
        tripId: String,
        eventId: String,
        kind: PhotoKind
    ) {
        enqueueBatch(files.map { it to null }, driverId, assignmentId, tripId, eventId, kind)
    }

    private suspend fun enqueueBatch(
        photos: List<Pair<File, String?>>,
        driverId: String,
        assignmentId: String,
        tripId: String,
        eventId: String?,
        kind: PhotoKind
    ) {
        require(photos.isNotEmpty())
        photos.forEach { (file, _) -> compressInPlace(file) }
        val rows = photos.map { (file, comment) ->
            PendingPhotoEntity(
                id = UUID.randomUUID().toString(),
                tripId = tripId,
                driverId = driverId,
                assignmentId = assignmentId,
                filePath = file.absolutePath,
                eventId = eventId,
                kind = kind.code,
                comment = comment
            )
        }
        dao.insertAll(rows)
        rows.forEach { photo ->
            diagnostics?.note("photo.queued", "assignment_id" to assignmentId, "trip_id" to tripId,
                "photo_id" to photo.id, "event_id" to eventId, "kind" to kind.code,
                "stage" to photo.comment?.takeIf { kind in requiredVehiclePhotoKinds && it in vehiclePhotoSides })
        }
    }

    // Шаг откатили кнопкой «Отмена», пока он не ушёл в 1С: его фото тоже не
    // должны уйти — иначе в 1С окажутся снимки к несуществующему событию.
    suspend fun discardForEvent(eventId: String) {
        dao.getByEvent(eventId).forEach { photo ->
            dao.deleteById(photo.id)
            File(photo.filePath).delete()
        }
    }

    fun observePendingCount(): Flow<Int> = dao.observePendingCount()

    fun observeLastRejected(): Flow<PendingPhotoEntity?> = dao.observeLastRejected()

    // Пробует отправить все ещё не загруженные фото. Каждое — независимо:
    // одно упавшее не должно блокировать остальные (в очереди могут быть
    // фото с разных ездок/попыток).
    suspend fun uploadPending() {
        for (photo in dao.getPending()) {
            val file = File(photo.filePath)
            if (!file.exists()) {
                diagnostics?.note("photo.file_missing", "assignment_id" to photo.assignmentId, "photo_id" to photo.id)
                // Файл потеряли (переустановка, чистка кэша ОС) — тащить
                // в очереди уже нечего, убираем запись, чтобы не зависала.
                dao.deleteById(photo.id)
                continue
            }
            diagnostics?.note("photo.upload_started", "assignment_id" to photo.assignmentId, "photo_id" to photo.id, "kind" to photo.kind)
            runCatching {
                api.uploadDocument(
                    photoId = photo.id.toRequestBody("text/plain".toMediaType()),
                    driverId = photo.driverId.toRequestBody("text/plain".toMediaType()),
                    assignmentId = photo.assignmentId.toRequestBody("text/plain".toMediaType()),
                    tripId = photo.tripId.takeIf { it.isNotEmpty() }?.toRequestBody("text/plain".toMediaType()),
                    comment = photo.comment?.toRequestBody("text/plain".toMediaType()),
                    takenAt = photo.tripId.takeIf { it.isEmpty() }?.let {
                        DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                            Instant.ofEpochMilli(photo.enqueuedAt).atZone(DRIVER_TIME_ZONE).toOffsetDateTime()
                        ).toRequestBody("text/plain".toMediaType())
                    },
                    eventId = photo.eventId?.toRequestBody("text/plain".toMediaType()),
                    kind = photo.kind?.toRequestBody("text/plain".toMediaType()),
                    photo = MultipartBody.Part.createFormData(
                        "photo",
                        file.name,
                        file.asRequestBody("image/jpeg".toMediaType())
                    )
                )
            }.onSuccess {
                diagnostics?.note("photo.confirmed", "assignment_id" to photo.assignmentId, "photo_id" to photo.id, "kind" to photo.kind)
                if (PhotoKind.fromCode(photo.kind.orEmpty()) in requiredVehiclePhotoKinds) {
                    dao.markUploaded(photo.id)
                } else {
                    dao.deleteById(photo.id)
                }
                // Шлюз отвечает успехом только после того, как 1С приняла фото,
                // и сам держит копию ещё 7 дней (DOCUMENT_DELIVERED_RETENTION_DAYS).
                // Раньше файл оставался на телефоне навсегда — 1–1,5 МБ на снимок.
                file.delete()
            }.onFailure { error ->
                if (error is CancellationException) throw error
                currentCoroutineContext().ensureActive()
                diagnostics?.note("photo.upload_failed", "assignment_id" to photo.assignmentId,
                    "photo_id" to photo.id, "exception" to error.javaClass.simpleName)
                Log.e("DocumentRepository", "Photo upload failed: id=${photo.id}", error)
                // Запись остаётся, подхватится следующим «Повторить» — но
                // раньше причина здесь терялась молча, водитель видел только
                // голую цифру «не отправлено». Частый случай — 1С временно
                // не принимает фото (502 от шлюза), это не наш баг и не
                // повод трогать сам факт «Разгрузился», уже ушедший отдельно.
                dao.markRejected(photo.id, error.userMessage())
            }
        }
        deleteOrphanFiles()
    }

    // Файлы, на которые очередь не ссылается: отправленные до того, как их
    // начали удалять сразу, и брошенные (приложение закрыли посреди съёмки).
    // Свежие не трогаем — снимок, который водитель ещё смотрит в превью,
    // в очередь пока не попал.
    private suspend fun deleteOrphanFiles() = withContext(Dispatchers.IO) {
        val referenced = dao.getAllFilePaths().toSet()
        val cutoff = System.currentTimeMillis() - ORPHAN_MIN_AGE_MILLIS
        photosDir.listFiles()
            ?.filter { it.absolutePath !in referenced && it.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }

    // Даунсемплинг по разрешению + подбор качества JPEG, пока файл не
    // влезет в лимит. Камера отдаёт полноразмерный снимок (может быть
    // 4000×3000 и больше 5 МБ) — для читаемой подписи на накладной
    // это избыточно.
    private suspend fun compressInPlace(file: File) = withContext(Dispatchers.IO) {
        val bitmap = decodeUpright(file, MAX_PHOTO_DIMENSION) ?: error("Не удалось прочитать фото")

        var quality = 90
        var bytes: ByteArray
        do {
            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
            bytes = stream.toByteArray()
            quality -= 10
        } while (bytes.size > MAX_PHOTO_BYTES && quality >= 40)
        bitmap.recycle()

        file.writeBytes(bytes)
    }
}
