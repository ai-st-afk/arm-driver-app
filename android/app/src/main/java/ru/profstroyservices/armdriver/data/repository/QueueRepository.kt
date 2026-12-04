package ru.profstroyservices.armdriver.data.repository

import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import ru.profstroyservices.armdriver.data.network.userMessage
import javax.inject.Inject
import javax.inject.Singleton

// Окно отмены шага — 5 секунд, события лежат
// в очереди непосланными всё это время специально, не потому что что-то не
// работает. Чуть больше — запас на обычный сетевой круг после самого flush().
private const val QUIET_GRACE_MILLIS = 6_000L

data class QueueState(
    val pendingCount: Int = 0,
    // Причина отказа 1С по конкретному событию (поштучный ответ) —
    // отличается от networkError: тут запрос дошёл, но 1С не приняла.
    val rejectionReason: String? = null,
    // То же самое, но по фото — отдельный поток от событий (у 1С это
    // вообще другой эндпоинт), поэтому и причина отдельная. Частый случай —
    // 1С временно не принимает фото, а события при этом уходят нормально.
    val photoRejectionReason: String? = null,
    // Запрос вообще не дошёл до шлюза (нет сети, шлюз недоступен и т.п.) —
    // такое не попадает в lastError ни одного события, раньше водитель
    // видел только счётчик без единого объяснения.
    val networkError: String? = null
)

// Вся исходящая очередь одним объектом: события и фото. Водителю неважно,
// что именно не ушло — важно, что очередь не пуста. Раньше отправка жила
// только в RoadmapViewModel, поэтому события уровня смены («Ознакомился и
// принял», «Начать смену» и старые «Закончить смену») могли остаться в телефоне
// навсегда — их экран отправку не дёргал (инвариант 6 из AGENTS.md).
@Singleton
class QueueRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val events: EventQueueRepository,
    private val documents: DocumentRepository,
    private val diagnostics: DiagnosticJournal
) {
    // Запрос, который не долетел до шлюза, не попадает ни в чьё lastError —
    // это не ответ 1С, а провал самого похода в сеть. Держим последнюю
    // причину отдельно от БД-состояния, очищаем на следующий успешный flush.
    private val uploadMutex = Mutex()
    private val _networkError = MutableStateFlow<String?>(null)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    init {
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var validatedNetwork: Network? = null

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    if (validatedNetwork == network) validatedNetwork = null
                } else if (validatedNetwork != network) {
                    validatedNetwork = network
                    // При перезапуске приложения в БД ещё может действовать окно отмены.
                    flushAfterUndoWindow()
                }
            }

            override fun onLost(network: Network) {
                if (validatedNetwork == network) validatedNetwork = null
            }
        })
    }

    val state: Flow<QueueState> = combine(
        events.observeUnsentCount(),
        documents.observePendingCount(),
        events.observeLastRejected().map { it?.lastError },
        documents.observeLastRejected().map { it?.lastError },
        _networkError
    ) { unsentEvents, pendingPhotos, eventRejection, photoRejection, networkError ->
        QueueState(
            pendingCount = unsentEvents + pendingPhotos,
            rejectionReason = eventRejection,
            photoRejectionReason = photoRejection,
            networkError = networkError
        )
    }.withQuietGrace(QUIET_GRACE_MILLIS)

    // Падение одного потока не должно мешать другому: фото и события уходят
    // независимо (у 1С это вообще разные эндпоинты).
    fun flushAfterUndoWindow() {
        appScope.launch {
            delay(TRIP_UNDO_WINDOW_MILLIS)
            flush()
        }
    }

    suspend fun flush() = appScope.async {
        uploadMutex.withLock {
            if (connectivity.activeNetwork == null) {
                diagnostics.note("queue.deferred", "reason" to "offline")
                return@withLock
            }
            val failure = flushQueues(events::sendPending, documents::uploadPending)
            if (failure != null) {
                diagnostics.note("queue.flush_failed", "exception" to failure.javaClass.simpleName)
                Log.e("QueueRepository", "Queue upload failed", failure)
            }
            _networkError.value = failure?.userMessage()
        }
    }.await()

    suspend fun retryRejected() {
        diagnostics.note("queue.retry")
        events.resetRejections()
        flush()
    }
}

internal suspend fun flushQueues(
    sendEvents: suspend () -> Unit,
    uploadDocuments: suspend () -> Unit
): Throwable? {
    // Отмена корутины не должна превращаться в ошибку сети в баннере.
    currentCoroutineContext().ensureActive()
    val eventsResult = runCatching { sendEvents() }.onFailure {
        if (it is CancellationException) throw it
    }
    currentCoroutineContext().ensureActive()
    val documentsResult = runCatching { uploadDocuments() }.onFailure {
        if (it is CancellationException) throw it
    }
    currentCoroutineContext().ensureActive()
    return eventsResult.exceptionOrNull() ?: documentsResult.exceptionOrNull()
}

// Без этой задержки баннер «Не отправлено» загорался на каждое нажатие
// кнопки — очередь действительно непуста первые секунды, но это окно
// отмены шага и обычная сетевая
// задержка, не застрявшая очередь (инвариант 6 из AGENTS.md — про вторую,
// а не про первую). Подтверждённый отказ
// (rejectionReason/photoRejectionReason/networkError) показываем сразу,
// без задержки — это уже не «подождём», а факт.
@OptIn(ExperimentalCoroutinesApi::class)
fun Flow<QueueState>.withQuietGrace(graceMillis: Long): Flow<QueueState> = transformLatest { raw ->
    val confirmedFailure = raw.rejectionReason != null || raw.photoRejectionReason != null || raw.networkError != null
    if (raw.pendingCount == 0 || confirmedFailure) {
        emit(raw)
    } else {
        delay(graceMillis)
        emit(raw)
    }
}
