package ru.profstroyservices.armdriver.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Retrofit
import ru.profstroyservices.armdriver.data.db.AppDatabase
import ru.profstroyservices.armdriver.data.db.PendingEventEntity
import ru.profstroyservices.armdriver.data.location.GeoTagProvider
import ru.profstroyservices.armdriver.data.network.EventResultDto
import ru.profstroyservices.armdriver.data.network.EventsRequest
import ru.profstroyservices.armdriver.data.network.EventsResponse
import ru.profstroyservices.armdriver.data.network.GatewayApi
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class EventQueueDeliveryTest {
    @Test
    fun retryPreservesFactTimeAndGuidAfterLostResponse() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val json = Json { ignoreUnknownKeys = true }
        val jsonType = "application/json".toMediaType()
        val requests = mutableListOf<EventsRequest>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer()
            requireNotNull(request.body).writeTo(body)
            val events = json.decodeFromString(EventsRequest.serializer(), body.readUtf8())
            requests += events
            if (requests.size == 1) throw IOException("Ответ потерян")
            val response = EventsResponse(status = "ok", events = events.events.map {
                EventResultDto(id = it.id, accepted = true)
            })
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(json.encodeToString(EventsResponse.serializer(), response).toResponseBody(jsonType))
                .build()
        }.build()
        val api = Retrofit.Builder().baseUrl("http://127.0.0.1/")
            .client(client).addConverterFactory(json.asConverterFactory(jsonType))
            .build().create(GatewayApi::class.java)

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.pendingEventDao()
            val queue = EventQueueRepository(dao, api, GeoTagProvider(context))
            val arrived = PendingEventEntity(
                id = "arrival", type = EventTypes.PRIBYL_NA_POGRUZKU, driverId = "driver",
                assignmentId = "assignment", tripId = "trip", time = "2026-12-03T08:48:23+04:00", comment = ""
            )
            val loaded = arrived.copy(id = "loaded", type = EventTypes.ZAGRUZILSYA_V_PUT, time = "2026-12-03T08:44:38+03:00")
            val undoable = loaded.copy(id = "undoable", time = "2026-12-03T09:00:00+03:00", sendNotBefore = Long.MAX_VALUE)
            listOf(loaded, arrived, undoable).forEach { dao.insert(it) }

            assertTrue(runCatching { queue.sendPending() }.exceptionOrNull() is IOException)
            assertEquals(3, dao.getUnsent().size)
            assertFalse(queue.cancelPending(arrived.id))
            assertTrue(queue.cancelPending(undoable.id))

            queue.sendPending()
            assertEquals(requests[0], requests[1])
            assertEquals(listOf(arrived.id, loaded.id), requests[1].events.map { it.id })
            assertEquals(listOf(arrived.time, loaded.time), requests[1].events.map { it.time })
            assertTrue(dao.getUnsent().isEmpty())
            val history = queue.observeAll().first().associateBy { it.id }
            assertNotNull(history.getValue(arrived.id).confirmedAt)
            assertEquals(arrived.time, history.getValue(arrived.id).time)
        } finally {
            db.close()
        }
    }
}
