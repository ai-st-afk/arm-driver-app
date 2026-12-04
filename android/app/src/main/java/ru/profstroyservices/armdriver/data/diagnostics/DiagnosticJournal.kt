package ru.profstroyservices.armdriver.data.diagnostics

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ru.profstroyservices.armdriver.BuildConfig
import ru.profstroyservices.armdriver.data.settings.DriverSettingsRepository
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

internal const val DIAGNOSTICS_PATH = "api/mobile/diagnostics"

@Serializable
data class DiagnosticEntry(
    val id: String,
    val time: String,
    val run_id: String,
    val uptime_ms: Long,
    val app_version: String,
    val android_api: Int,
    val driver_id: String? = null,
    val action: String,
    val fields: Map<String, String> = emptyMap()
)

@Serializable
data class DiagnosticBatch(val device_id: String, val entries: List<DiagnosticEntry>)

@Serializable
data class DiagnosticAck(val accepted_ids: List<String>)

@Singleton
class DiagnosticJournal internal constructor(
    private val context: Context,
    private val settings: DriverSettingsRepository,
    databaseName: String
) {
    @Inject constructor(@ApplicationContext context: Context, settings: DriverSettingsRepository) :
        this(context, settings, "diagnostics.db")

    private val runId = UUID.randomUUID().toString()
    private val json = Json { ignoreUnknownKeys = true }
    private val writer = Executors.newSingleThreadExecutor()
    private val db = object : SQLiteOpenHelper(context, databaseName, null, 1) {
        override fun onCreate(database: SQLiteDatabase) {
            database.execSQL("CREATE TABLE journal (seq INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, entry TEXT NOT NULL)")
        }

        override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    @Volatile private var driverId: String? = null

    fun start(scope: CoroutineScope) {
        scope.launch { settings.driverId.collect { driverId = it?.takeIf(guid::matches) } }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                persist(entry("app.crash", mapOf(
                    "exception" to error.javaClass.simpleName,
                    "frames" to error.stackTrace.take(8).joinToString("|") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                )))
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
        note("app.started")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            writer.execute { recordPreviousExit() }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun recordPreviousExit() {
        runCatching {
            val activity = context.getSystemService(ActivityManager::class.java)
            val exit = activity.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
                ?: return
            val state = context.getSharedPreferences("diagnostic_state", Context.MODE_PRIVATE)
            if (exit.timestamp <= state.getLong("last_exit", 0)) return
            val data = entry("app.previous_exit", mapOf(
                "reason" to exit.reason.toString(),
                "status" to exit.status.toString()
            )).copy(time = Instant.ofEpochMilli(exit.timestamp).toString())
            if (persist(data)) state.edit().putLong("last_exit", exit.timestamp).apply()
        }.onFailure { Log.w("DiagnosticJournal", "Cannot read previous application exit", it) }
    }

    fun note(action: String, vararg fields: Pair<String, Any?>) {
        val safeFields = fields.mapNotNull { (key, value) ->
            value?.let { key to it.toString().take(if (key == "frames") 1024 else 160) }
        }.toMap()
        val entry = entry(action, safeFields)
        writer.execute { persist(entry) }
    }

    private fun entry(action: String, fields: Map<String, String>) = DiagnosticEntry(
        id = UUID.randomUUID().toString(), time = Instant.now().toString(), run_id = runId,
        uptime_ms = SystemClock.elapsedRealtime(), app_version = BuildConfig.VERSION_NAME,
        android_api = Build.VERSION.SDK_INT, driver_id = driverId, action = action, fields = fields
    )

    private fun persist(entry: DiagnosticEntry): Boolean {
        try {
            val database = db.writableDatabase
            database.beginTransaction()
            try {
                database.insertOrThrow("journal", null, ContentValues().apply {
                    put("id", entry.id)
                    put("entry", json.encodeToString(DiagnosticEntry.serializer(), entry))
                })
                database.execSQL("DELETE FROM journal WHERE seq <= (SELECT seq FROM journal ORDER BY seq DESC LIMIT 1 OFFSET 10000)")
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            return true
        } catch (error: Exception) {
            Log.w("DiagnosticJournal", "Cannot persist diagnostic entry", error)
            return false
        }
    }

    // Удаляем по GUID после подтверждения. Новые строки при этом остаются.
    suspend fun pending(): List<DiagnosticEntry> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT entry FROM journal ORDER BY seq LIMIT 64", null).use { rows ->
            buildList {
                while (rows.moveToNext()) add(json.decodeFromString(DiagnosticEntry.serializer(), rows.getString(0)))
            }
        }
    }

    suspend fun acknowledge(ids: List<String>) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (ids.isNotEmpty()) {
            db.writableDatabase.delete("journal", "id IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
        }
        Unit
    }

    private companion object {
        val guid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    }
}
