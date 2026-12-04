package ru.profstroyservices.armdriver.data.diagnostics

import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.profstroyservices.armdriver.data.settings.DriverSettingsRepository
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DiagnosticJournalTest {
    @Test
    fun offlineRecordSurvivesReopeningAndOnlyAcknowledgedRowsAreRemoved() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = DriverSettingsRepository(PreferenceDataStoreFactory.create {
            context.preferencesDataStoreFile("diagnostic-test-" + UUID.randomUUID())
        })
        val databaseName = "diagnostic-test-" + UUID.randomUUID()
        val firstJournal = DiagnosticJournal(context, settings, databaseName)
        val assignment = UUID.randomUUID().toString()
        firstJournal.note("camera.side_confirmed", "assignment_id" to assignment, "step" to 4)
        firstJournal.note("photo.queued", "assignment_id" to assignment)
        val records = withTimeout(5_000) {
            var pending = firstJournal.pending()
            while (pending.size < 2) {
                delay(10)
                pending = firstJournal.pending()
            }
            pending
        }
        val reopened = DiagnosticJournal(context, settings, databaseName)
        assertEquals(listOf("camera.side_confirmed", "photo.queued"), records.map { it.action })
        assertEquals(records, reopened.pending())
        reopened.acknowledge(listOf(records.first().id))
        assertEquals(listOf(records.last()), reopened.pending())
        reopened.acknowledge(listOf(records.last().id))
        assertTrue(reopened.pending().isEmpty())
    }
}
