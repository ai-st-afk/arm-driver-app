package ru.profstroyservices.armdriver.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

// Локальная очередь событий. GUID (id) генерируется на телефоне в момент
// события. Подтверждённая 1С строка остаётся в локальной истории.
@Entity(tableName = "pending_events")
data class PendingEventEntity(
    @PrimaryKey val id: String,
    val type: String,
    val driverId: String,
    val assignmentId: String,
    val tripId: String?,
    val slotId: String? = null,
    val time: String,
    val comment: String,
    val reason: String? = null,
    val reasonCode: String? = null,
    val sent: Boolean = false,
    // Текст отказа 1С по этому событию (поштучный ответ, инвариант 2).
    // Водителю без него видно только «не отправлено», а не что чинить.
    val lastError: String? = null,
    // Водитель отменил шаг сам (кнопка «Отмена» — случайный повторный тап
    // и т.п.), пока событие ещё не ушло в 1С. Строку не удаляем, а помечаем:
    // 1) отмена должна остаться видна в «Истории», а не пропасть бесследно;
    // 2) doneTypes/sendPending читают эту же таблицу и обязаны отменённый
    //    шаг игнорировать, как будто его и не было.
    val cancelled: Boolean = false,
    // Версия разнарядки, которую водитель видел в момент события. Нужна для
    // Ознакомления: 1С сбрасывает его при новой версии разнарядки и без
    // повторного отбивает НачалоСмены. В 1С не отправляется. null — событие
    // записано до появления колонки.
    val assignmentVersion: Int? = null,
    // Разовая геометка в момент нажатия кнопки (GeoTagProvider), контракт
    // 1С — architecture.md §14, п.9. Все четыре поля либо заполнены вместе,
    // либо все null: нет валидного фикса — геометки не было вообще, а не
    // "0.0, 0.0" (1С прямо просит не слать такое).
    val latitude: Double? = null,
    val longitude: Double? = null,
    val locationAccuracy: Int? = null,
    val locationFixTime: String? = null,
    val sendNotBefore: Long? = null,
    val firstAttemptAt: String? = null,
    val confirmedAt: String? = null,
    val workIntervalId: String? = null,
    val workResultVersions: String? = null
)
