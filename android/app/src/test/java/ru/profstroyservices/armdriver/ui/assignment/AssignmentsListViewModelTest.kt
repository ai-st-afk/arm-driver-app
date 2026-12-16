package ru.profstroyservices.armdriver.ui.assignment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.profstroyservices.armdriver.data.db.PendingEventEntity
import ru.profstroyservices.armdriver.data.network.AssignmentDto
import ru.profstroyservices.armdriver.data.network.AssignmentLinkDto
import ru.profstroyservices.armdriver.data.network.LoadingTaskDto
import ru.profstroyservices.armdriver.data.network.PersonDto
import ru.profstroyservices.armdriver.data.network.PointDto
import ru.profstroyservices.armdriver.data.network.TripDto
import ru.profstroyservices.armdriver.data.network.VehicleDto
import ru.profstroyservices.armdriver.data.network.WorkIntervalDto
import ru.profstroyservices.armdriver.data.repository.EventTypes
import ru.profstroyservices.armdriver.data.repository.WORK_WAITING
import ru.profstroyservices.armdriver.data.repository.assignmentState
import java.time.LocalDate

class AssignmentsListViewModelTest {

    @Test
    fun `loading attempts stay together and do not replace current shift`() {
        val regular = assignmentState(assignment("shift", day = "2026-12-03"),
            listOf(event("shift", EventTypes.NACHALO_SMENY)))
        fun loading(id: String, slot: String, attempt: Int) = assignmentState(
            assignment(id, day = "2026-12-03", trips = emptyList()).copy(
                loadingTask = LoadingTaskDto(slot, id, attempt, "Исполнитель", "Назначена", "Завод")
            ), emptyList()
        )
        val result = assignmentsListState(listOf(loading("a1", "slot-a", 1), loading("b1", "slot-b", 1),
            regular, loading("a2", "slot-a", 2)))

        assertEquals("shift", result.current?.id)
        assertEquals(listOf("shift", "a2", "a1", "b1"), result.assignments.map { it.id })
        assertTrue(result.assignments.drop(1).all { it.isLoadingTask && !it.isPending })
    }

    private var eventSeq = 0

    private fun trip(id: String, order: Int, loadName: String = "", unloadName: String = "") = TripDto(
        id = id,
        order = order,
        status = "Активна",
        loadPoint = PointDto(name = loadName),
        unloadPoint = PointDto(name = unloadName)
    )

    private fun assignment(
        id: String,
        status: String = "Активна",
        day: String = "2026-09-22",
        trips: List<TripDto> = listOf(trip("$id-t1", 1))
    ) = AssignmentDto(
        id = id,
        version = 1,
        number = id,
        departureDay = day,
        status = status,
        driver = PersonDto(id = "driver"),
        vehicle = VehicleDto(id = "vehicle"),
        trips = trips
    )

    private fun event(assignmentId: String, type: String, tripId: String? = null) = PendingEventEntity(
        id = "e${eventSeq++}",
        type = type,
        driverId = "driver",
        assignmentId = assignmentId,
        tripId = tripId,
        time = "2026-09-22T0${eventSeq % 10}:00:00+03:00",
        comment = ""
    )

    @Test
    fun `newer departure day sorts above older`() {
        val older = assignmentState(assignment("A", day = "2026-09-20"), emptyList())
        val newer = assignmentState(assignment("B", day = "2026-09-22"), emptyList())

        val ids = assignmentsListState(listOf(older, newer)).assignments.map { it.id }

        assertEquals(listOf("B", "A"), ids)
    }

    @Test
    fun `new or accepted assignment is marked pending`() {
        val new = assignmentState(assignment("A"), emptyList())
        val accepted = assignmentState(assignment("B"), listOf(event("B", EventTypes.OZNAKOMLENIE)))

        val summaries = assignmentsListState(listOf(new, accepted)).assignments.associateBy { it.id }

        assertTrue(summaries["A"]!!.isPending)
        assertTrue(summaries["B"]!!.isPending)
    }

    @Test
    fun `in shift assignment is not pending`() {
        val state = assignmentState(
            assignment("A").copy(vehicle = VehicleDto(id = "vehicle", name = "КАМАЗ", plate = "А660ХХ43")),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )

        val summary = assignmentsListState(listOf(state)).assignments.single()

        assertEquals(false, summary.isPending)
        assertEquals("А660ХХ43", summary.vehicleLabel)
        assertEquals("в работе", summary.statusLabel)
    }

    @Test
    fun `finished assignment carries a trips summary`() {
        val a = assignment(
            "A",
            trips = listOf(trip("A-t1", 1, loadName = "Киров", unloadName = "Мураши"))
        )
        val state = assignmentState(
            a,
            listOf(
                event("A", EventTypes.OZNAKOMLENIE),
                event("A", EventTypes.NACHALO_SMENY),
                event("A", EventTypes.OKONCHANIE_SMENY)
            )
        )

        val summary = assignmentsListState(listOf(state)).assignments.single()

        assertEquals("Киров → Мураши", summary.tripsSummary)
    }

    @Test
    fun `current shift stays above tomorrow assignment`() {
        val current = assignmentState(
            assignment("A", day = "2026-09-22"),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )
        val tomorrow = assignmentState(assignment("B", day = "2026-09-23"), emptyList())

        val ids = assignmentsListState(listOf(tomorrow, current)).assignments.map { it.id }

        assertEquals(listOf("A", "B"), ids)
    }

    @Test
    fun `current work day is first and assignment updates do not swap tomorrow cards`() {
        fun work(id: String, day: String) =
            assignmentState(assignment(id, day = day).copy(workState = WORK_WAITING), emptyList())
        val today = work("137", "2026-12-16")
        val tomorrowA = work("135", "2026-12-17")
        val tomorrowB = work("136", "2026-12-17")
        val expected = listOf("137", "135", "136")
        assertEquals(expected, assignmentsListState(listOf(tomorrowA, today, tomorrowB)).assignments.map { it.id })
        assertEquals(expected, assignmentsListState(listOf(tomorrowB, today, tomorrowA)).assignments.map { it.id })
    }

    @Test
    fun `summary shows each planned work interval instead of hiding the break`() {
        val split = assignment("139", day = "2026-12-16").copy(
            workState = WORK_WAITING,
            planDepart = "2026-12-16T07:00:00+03:00",
            planReturn = "2026-12-16T19:45:00+03:00",
            workIntervals = listOf(
                WorkIntervalDto("morning", "Запланирован", "2026-12-16T07:00:00+03:00", "2026-12-16T07:45:00+03:00"),
                WorkIntervalDto("evening", "Запланирован", "2026-12-16T19:00:00+03:00", "2026-12-16T19:45:00+03:00")
            )
        )
        val summary = assignmentsListState(listOf(assignmentState(split, emptyList()))).assignments.single()
        assertEquals("07:00–07:45 · 19:00–19:45", summary.plannedWork)
    }

    @Test
    fun `summary labels overnight return and only shows times received from 1C`() {
        val planned = assignment("A", day = "2026-12-16").copy(
            planDepart = "2026-12-16T19:00:00+00:00",
            planReturn = "2026-12-17T02:00:00+03:00"
        )
        fun summary(dto: AssignmentDto) = assignmentsListState(listOf(assignmentState(dto, emptyList()))).assignments.single()
        assertEquals("22:00–17.12 02:00", summary(planned).plannedWork)
        assertEquals("с 22:00", summary(planned.copy(planReturn = "")).plannedWork)
        assertEquals(null, summary(planned.copy(planDepart = null, planReturn = null)).plannedWork)
    }

    @Test
    fun `replaced assignment remains visible while new one is current`() {
        val old = assignmentState(
            assignment("OLD", status = "Заменена", trips = listOf(trip("old-trip", 1).copy(status = "Отменена")))
                .copy(replacement = AssignmentLinkDto("NEW", "37")),
            listOf(event("OLD", EventTypes.OZNAKOMLENIE), event("OLD", EventTypes.NACHALO_SMENY))
        )
        val replacement = assignmentState(
            assignment("NEW", trips = listOf(trip("new-trip", 1)))
                .copy(basis = AssignmentLinkDto("OLD", "36"), shiftStarted = true),
            emptyList()
        )
        val loaded = assignmentsListState(listOf(old, replacement))

        assertEquals("NEW", loaded.current?.id)
        assertEquals(setOf("OLD", "NEW"), loaded.assignments.map { it.id }.toSet())
    }

    @Test
    fun `new assignment shows trips before acknowledge`() {
        val state = assignmentState(
            assignment("A", trips = listOf(trip("A-t1", 1, loadName = "Киров", unloadName = "Мураши"))),
            emptyList()
        )

        val summary = assignmentsListState(listOf(state)).assignments.single()

        assertEquals("Киров → Мураши", summary.tripsSummary)
    }

    @Test
    fun `tomorrow is distinguished from other future dates`() {
        val today = LocalDate.parse("2026-09-22")

        assertTrue(isTomorrowAssignment("2026-09-23", today))
        assertTrue(isFutureAssignment("2026-09-24", today))
        assertEquals(false, isTomorrowAssignment("2026-09-24", today))
        assertEquals(false, isFutureAssignment("2026-09-22", today))
    }
}
