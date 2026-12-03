package ru.profstroyservices.armdriver.data.location

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GeoTagProviderTest {
    @Test
    fun `missing location callback cannot hold an event indefinitely`() = runTest {
        assertNull(lastKnownWithin(1_000) { awaitCancellation() })
    }

    @Test
    fun `available cached location is preserved`() = runTest {
        assertEquals("cached", lastKnownWithin(1_000) { "cached" })
    }
}
