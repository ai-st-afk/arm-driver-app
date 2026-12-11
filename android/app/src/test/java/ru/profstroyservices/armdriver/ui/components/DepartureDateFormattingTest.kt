package ru.profstroyservices.armdriver.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class DepartureDateFormattingTest {
    @Test
    fun departureDateUsesDayMonthAndYearWithDots() {
        assertEquals("11.12.2026", formatDepartureDate("2026-12-11"))
        assertEquals("05.03.2027", formatDepartureDate("2027-03-05"))
    }

    @Test
    fun listShowsFullDateEvenForRelativeDays() {
        val today = LocalDate.of(2026, 12, 31)
        assertEquals("Вчера · 30.12.2026", assignmentDateLabel("2026-12-30", today))
        assertEquals("Сегодня · 31.12.2026", assignmentDateLabel("2026-12-31", today))
        assertEquals("Завтра · 01.01.2027", assignmentDateLabel("2027-01-01", today))
        assertEquals("05.03.2027", assignmentDateLabel("2027-03-05", today))
    }
}
