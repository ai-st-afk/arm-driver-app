package ru.profstroyservices.armdriver.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.profstroyservices.armdriver.data.db.PendingEventEntity
import ru.profstroyservices.armdriver.data.network.AssignmentDto
import ru.profstroyservices.armdriver.data.network.AssignmentLinkDto
import ru.profstroyservices.armdriver.data.network.PersonDto
import ru.profstroyservices.armdriver.data.network.PointDto
import ru.profstroyservices.armdriver.data.network.TripDto
import ru.profstroyservices.armdriver.data.network.TripStagesDto
import ru.profstroyservices.armdriver.data.network.VehicleDto
import ru.profstroyservices.armdriver.data.network.WorkActionDto
import ru.profstroyservices.armdriver.data.network.WorkIntervalDto
import java.time.LocalDate

class AssignmentStateTest {

    @Test
    fun traineeAssignmentNeverBecomesDriverCurrentAssignment() {
        val trainee = assignmentState(assignment("T").copy(viewerRole = "trainee"), emptyList())
        val driver = assignmentState(assignment("D"), emptyList())
        assertNull(currentAssignment(listOf(trainee)))
        assertEquals("D", currentAssignment(listOf(trainee, driver))?.id)
        assertFalse(trainee.canMarkTrips)
        assertFalse(trainee.canStartShift)
    }

    @Test
    fun additionalDriverCannotActEvenWhenTheShiftIsInProgress() {
        val preview = assignmentState(
            assignment("P", keysIssued = true).copy(viewerRole = "additional_driver", shiftStarted = true),
            emptyList()
        )
        assertFalse(preview.canMarkTrips)
        assertFalse(preview.canMarkTripStep("P-t1", EventTypes.PRIBYL_NA_POGRUZKU))
        assertFalse(preview.canStartShift)
        assertNull(currentAssignment(listOf(preview)))
    }

    @Test
    fun sameNumberAndDayDoNotChangeCurrentWhenCacheOrderChanges() {
        val first = assignmentState(assignment("A").copy(number = "00000000001"), emptyList())
        val second = assignmentState(assignment("B").copy(number = "00000000001"), emptyList())
        val third = assignmentState(assignment("C").copy(number = "00000000001"), emptyList())
        for (order in listOf(
            listOf(first, second, third), listOf(second, third, first), listOf(third, first, second),
            listOf(third, second, first), listOf(second, first, third), listOf(first, third, second)
        )) {
            assertEquals("A", currentAssignment(order)?.id)
        }
    }

    @Test
    fun equalShiftStartTimesDoNotChangeCurrentWhenCacheOrderChanges() {
        val sameTime = "2026-10-15T10:00:00+03:00"
        val first = assignmentState(assignment("A"), listOf(event("A", EventTypes.NACHALO_SMENY, time = sameTime)))
        val second = assignmentState(assignment("B"), listOf(event("B", EventTypes.NACHALO_SMENY, time = sameTime)))
        assertEquals(currentAssignment(listOf(first, second))?.id, currentAssignment(listOf(second, first))?.id)
    }

    @Test
    fun workSwitchWaitsFor1CAndOpensOnlyTripsOfItsNewInterval() {
        val morning = WorkIntervalDto("morning", "Завершён")
        val evening = WorkIntervalDto("evening", "Запланирован", planStart = "2026-09-22T17:30:00+03:00")
        val routeA = assignment("A", version = 13, keysIssued = true, trips = listOf(
            trip("morning-trip", 1).copy(workIntervalId = morning.id),
            trip("evening-trip", 2).copy(workIntervalId = evening.id)
        )).copy(shiftStarted = true, workState = WORK_PAUSED,
            workIntervals = listOf(morning, evening), workAction = WorkActionDto("Возобновить", evening.id, true))
        val ack = event("A", EventTypes.OZNAKOMLENIE, version = 13)
        val resume = event("A", EventTypes.RESUME_WORK, version = 13, sent = true).copy(workIntervalId = evening.id)
        val waiting = assignmentState(routeA, listOf(ack, resume)).copy(workTransitionPending = true)
        assertTrue(resume.isWorkTransitionPending)
        assertTrue(resume.copy(confirmedAt = "2026-09-22T15:23:00+03:00", workResultVersions = "[]").isWorkTransitionPending)
        assertFalse(waiting.canMarkTrips)
        assertEquals("Ожидает подтверждения 1С и обновления разнарядок", waiting.workTransition()?.blockedReason)
        assertFalse(resume.copy(lastError = "В работе другая машина").isWorkTransitionPending)

        val available = waiting.copy(workTransitionPending = false)
        assertEquals(EventTypes.RESUME_WORK, available.workTransition()?.eventType)
        assertNull(available.workTransition()?.blockedReason)
        assertFalse(available.canStartShift)
        assertEquals("Сначала приостановите работу на другой машине",
            available.copy(otherActiveWork = true).workTransition()?.blockedReason)

        val running = assignmentState(routeA.copy(version = 14, workState = WORK_ACTIVE,
            workIntervals = listOf(morning, evening.copy(state = WORK_ACTIVE)),
            workAction = WorkActionDto("Приостановить", evening.id, false, "Есть начатая ездка")
        ), listOf(ack, resume), ackRequiredVersion = 13)
        assertEquals(AssignmentPhase.IN_SHIFT, running.phase)
        assertEquals("evening-trip", running.activeTrip?.trip?.id)
        assertFalse(running.canMarkTripStep("morning-trip", EventTypes.PRIBYL_NA_POGRUZKU))
        assertTrue(running.canMarkTripStep("evening-trip", EventTypes.PRIBYL_NA_POGRUZKU))
        assertFalse(running.copy(conflictingActiveWork = true).canMarkTrips)
        assertEquals("Есть начатая ездка", running.workTransition()?.blockedReason)

        val finished = assignmentState(routeA.copy(workState = WORK_COMPLETE), listOf(ack))
        assertEquals(AssignmentPhase.FINISHED, finished.phase)
        assertFalse(finished.assignment.shiftClosed)
        assertNull(finished.workTransition())
    }

    @Test
    fun firstWorkIntervalNeverStartsOptimistically() {
        val today = LocalDate.of(2026, 9, 22)
        val first = WorkIntervalDto("first", "Запланирован")
        val route = assignment("A", keysIssued = true).copy(workState = WORK_WAITING, workIntervals = listOf(first))
        val ack = event("A", EventTypes.OZNAKOMLENIE)
        val start = event("A", EventTypes.NACHALO_SMENY, sent = true).copy(workIntervalId = first.id)
        val state = assignmentState(route, listOf(ack, start)).copy(workTransitionPending = true)
        assertEquals(AssignmentPhase.ACCEPTED, state.phase)
        assertFalse(state.canMarkTrips)
        val ready = state.copy(workTransitionPending = false)
        assertEquals(first.id, ready.workTransition(today)?.intervalId)
        assertNull(ready.workTransition(today)?.blockedReason)
        assertEquals("Начать работу можно в дату выезда", ready.workTransition(today.plusDays(1))?.blockedReason)
    }

    private var eventSeq = 0

    private fun trip(id: String, order: Int, status: String = "Активна") =
        TripDto(id = id, order = order, status = status, loadPoint = PointDto(), unloadPoint = PointDto())

    private fun assignment(
        id: String,
        version: Int = 1,
        status: String = "Активна",
        day: String = "2026-09-22",
        trips: List<TripDto> = listOf(trip("$id-t1", 1), trip("$id-t2", 2)),
        keysIssued: Boolean = false
    ) = AssignmentDto(
        id = id,
        version = version,
        number = id,
        departureDay = day,
        status = status,
        driver = PersonDto(id = "driver"),
        vehicle = VehicleDto(id = "vehicle"),
        trips = trips,
        keysIssued = keysIssued
    )

    private fun event(
        assignmentId: String,
        type: String,
        tripId: String? = null,
        version: Int? = 1,
        cancelled: Boolean = false,
        sent: Boolean = false,
        time: String = "2026-09-22T0${eventSeq % 10}:00:00+03:00"
    ) = PendingEventEntity(
        id = "e${eventSeq++}",
        type = type,
        driverId = "driver",
        assignmentId = assignmentId,
        tripId = tripId,
        time = time,
        comment = "",
        cancelled = cancelled,
        sent = sent,
        assignmentVersion = version
    )

    private fun completeTrip(assignmentId: String, tripId: String) =
        EventTypes.TRIP_CYCLE.map { event(assignmentId, it, tripId) }

    @Test
    fun newAssignmentWaitsForAcknowledge() {
        val state = assignmentState(assignment("A"), emptyList())
        assertEquals(AssignmentPhase.NEW, state.phase)
        assertFalse(state.needsReacknowledge)
        assertFalse(state.canMarkTrips)
    }

    @Test
    fun acknowledgeOfCurrentVersionAccepts() {
        val state = assignmentState(assignment("A"), listOf(event("A", EventTypes.OZNAKOMLENIE)))
        assertEquals(AssignmentPhase.ACCEPTED, state.phase)
    }

    // Нововведение 2026-10-13: механик выдаёт ключи своим АРМ, отдельно от
    // диспетчера — до этого "Начать смену" недоступна, даже если
    // разнарядка принята (architecture.md §14).
    // Нововведение 2026-10-13: мы автоматически подтверждаем новую версию,
    // если разница между ней и старой — только ключи, чтобы водитель не
    // жал "Ознакомился и принял" заново из-за флага механика.
    @Test
    fun keysOnlyVersionBumpIsTrivial() {
        val old = assignment("A", version = 1, keysIssued = false)
        val new = assignment("A", version = 2, keysIssued = true)
        assertTrue(isTrivialKeysVersionBump(old, new))
    }

    @Test
    fun versionOrPhotoReceiptAloneDoesNotTriggerAnotherAcknowledgement() {
        val issued = assignment("A", version = 247, keysIssued = true)
            .copy(workState = WORK_WAITING, keysIssuedAt = "2026-09-22T07:00:00+03:00")
        val afterAck = issued.copy(version = 248)
        assertFalse(isTrivialKeysVersionBump(issued, afterAck))
        assertFalse(isTrivialKeysVersionBump(issued, afterAck.copy(vehicleKeysPhotosConfirmed = true)))
    }

    @Test
    fun routeChangeAlongsideVersionBumpIsNotTrivial() {
        val old = assignment("A", version = 1, keysIssued = false)
        val new = assignment("A", version = 2, keysIssued = true, trips = listOf(trip("A-t1", 1), trip("A-t3", 3)))
        assertFalse(isTrivialKeysVersionBump(old, new))
    }

    @Test
    fun sameVersionIsNotABumpAtAll() {
        val old = assignment("A", version = 1, keysIssued = false)
        val new = assignment("A", version = 1, keysIssued = true)
        assertFalse(isTrivialKeysVersionBump(old, new))
    }

    @Test
    fun olderVersionIsNeverTrivial() {
        val old = assignment("A", version = 2, keysIssued = true)
        val new = assignment("A", version = 1, keysIssued = false)
        assertFalse(isTrivialKeysVersionBump(old, new))
    }

    @Test
    fun acceptedWithoutKeysCannotStartShift() {
        val state = assignmentState(
            assignment("A", keysIssued = false),
            listOf(event("A", EventTypes.OZNAKOMLENIE))
        )
        assertEquals(AssignmentPhase.ACCEPTED, state.phase)
        assertFalse(state.canStartShift)
    }

    @Test
    fun acceptedWithKeysCanStartShift() {
        val state = assignmentState(
            assignment("A", keysIssued = true),
            listOf(event("A", EventTypes.OZNAKOMLENIE))
        )
        assertEquals(AssignmentPhase.ACCEPTED, state.phase)
        assertTrue(state.canStartShift)
        assertTrue(state.canStartShiftOn(LocalDate.parse("2026-09-22")))
    }

    @Test
    fun acceptedTomorrowCannotStartShiftToday() {
        val state = assignmentState(
            assignment("A", day = "2026-09-23", keysIssued = true),
            listOf(event("A", EventTypes.OZNAKOMLENIE))
        )
        assertFalse(state.canStartShiftOn(LocalDate.parse("2026-09-22")))
        assertTrue(state.canStartShiftOn(LocalDate.parse("2026-09-23")))
        assertFalse(state.canStartShiftOn(LocalDate.parse("2026-09-24")))
    }

    @Test
    fun invalidDepartureDayDoesNotAllowStart() {
        val state = assignmentState(
            assignment("A", day = "2026-09-", keysIssued = true),
            listOf(event("A", EventTypes.OZNAKOMLENIE))
        )
        assertFalse(state.canStartShiftOn(LocalDate.parse("2026-09-22")))
    }

    // Ключи выданы, но разнарядка ещё не принята (не было Ознакомления) —
    // фаза важнее: начинать смену рано вне зависимости от ключей.
    @Test
    fun newAssignmentCannotStartShiftEvenWithKeys() {
        val state = assignmentState(assignment("A", keysIssued = true), emptyList())
        assertEquals(AssignmentPhase.NEW, state.phase)
        assertFalse(state.canStartShift)
    }

    // 1С: новая версия до начала смены сбрасывает Ознакомление.
    @Test
    fun newVersionBeforeShiftRequiresAcknowledgeAgain() {
        val state = assignmentState(
            assignment("A", version = 2),
            listOf(event("A", EventTypes.OZNAKOMLENIE, version = 1))
        )
        assertEquals(AssignmentPhase.NEW, state.phase)
        assertTrue(state.needsReacknowledge)
    }

    @Test
    fun completedWorkAndClosedShiftStopRequestingAcknowledgement() {
        val route = assignment("A", version = 19).copy(workState = WORK_ACTIVE, shiftStarted = true)
        val acknowledgement = event("A", EventTypes.OZNAKOMLENIE, version = 14)

        assertTrue(assignmentState(route, listOf(acknowledgement)).needsReacknowledge)
        for (closed in listOf(route.copy(workState = WORK_COMPLETE), route.copy(shiftClosed = true))) {
            val state = assignmentState(closed, listOf(acknowledgement))
            assertEquals(AssignmentPhase.FINISHED, state.phase)
            assertFalse(state.needsReacknowledge)
        }
    }

    @Test
    fun acknowledgementUsesTheRevisionThatChangedTheRoute() {
        val route = assignment("A", version = 20).copy(workState = WORK_ACTIVE)
        val events = listOf(event("A", EventTypes.OZNAKOMLENIE, version = 14))

        assertEquals(15, assignmentState(route, events, ackRequiredVersion = 15).reacknowledgeVersion)
        assertEquals(20, assignmentState(route, events, ackRequiredVersion = 20).reacknowledgeVersion)
    }

    @Test
    fun unfinishedTripRemainsActive() {
        val state = assignmentState(
            assignment("A"),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY)) +
                completeTrip("A", "A-t1")
        )
        assertEquals(AssignmentPhase.IN_SHIFT, state.phase)
        assertTrue(state.canMarkTrips)
        assertFalse(state.allTripsResolved)
        assertEquals("A-t2", state.activeTrip?.trip?.id)
        assertEquals(1, state.tripsResolved)
    }

    @Test
    fun failedTripFromEventUnblocksNextTripOffline() {
        val state = assignmentState(
            assignment("A"),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY), event("A", EventTypes.SRYV, "A-t1"))
        )
        assertTrue(state.trips.first().isFailurePending)
        assertEquals("A-t2", state.activeTrip?.trip?.id)
    }

    @Test
    fun reroutedFailedTripKeepsLoadingButRequiresArrivalAtNewAddress() {
        val events = listOf(
            event("A", EventTypes.OZNAKOMLENIE),
            event("A", EventTypes.NACHALO_SMENY),
            event("A", EventTypes.PRIBYL_NA_POGRUZKU, "A-t1"),
            event("A", EventTypes.ZAGRUZILSYA_V_PUT, "A-t1"),
            event("A", EventTypes.PRIBYL_NA_RAZGRUZKU, "A-t1"),
            event("A", EventTypes.SRYV, "A-t1", sent = true)
        )
        val rerouted = assignment("A", version = 2, trips = listOf(
            trip("A-t1", 1, STATUS_ASSIGNED).copy(unloadPoint = PointDto(address = "Новый адрес")),
            trip("A-t2", 2, STATUS_ASSIGNED)
        ))
        val state = assignmentState(rerouted, events)
        val returned = state.trips.first()
        assertTrue(returned.returnedAfterFailure)
        assertFalse(returned.isFailed)
        assertTrue(EventTypes.ZAGRUZILSYA_V_PUT in returned.doneTypes)
        assertFalse(EventTypes.PRIBYL_NA_RAZGRUZKU in returned.doneTypes)
        assertEquals(EventTypes.PRIBYL_NA_RAZGRUZKU, returned.nextAction)
        assertEquals("A-t2", state.activeTrip?.trip?.id)
        assertTrue(state.canMarkTripStep("A-t1", EventTypes.PRIBYL_NA_RAZGRUZKU))
        assertFalse(state.canMarkTripStep("A-t1", EventTypes.RAZGRUZILSYA))
        assertTrue(state.needsReacknowledge)

        val arrived = assignmentState(
            rerouted,
            events + event("A", EventTypes.PRIBYL_NA_RAZGRUZKU, "A-t1", version = 2)
        )
        assertEquals("A-t2", arrived.activeTrip?.trip?.id)
        assertTrue(arrived.canMarkTripStep("A-t1", EventTypes.RAZGRUZILSYA))
    }

    @Test
    fun returnTripUsesUnloadingStepsButCannotReportSecondClientRefusal() {
        val state = assignmentState(
            assignment("A", trips = listOf(trip("A-t1", 1).copy(
                returnToDepot = true,
                nextStage = EventTypes.PRIBYL_NA_RAZGRUZKU,
                stages = ru.profstroyservices.armdriver.data.network.TripStagesDto(loaded = "2026-11-11T09:00:00+03:00")
            ))),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )
        val progress = state.trips.single()
        assertEquals(EventTypes.PRIBYL_NA_RAZGRUZKU, progress.nextAction)
        assertFalse(progress.isClientRefusalAvailable)
    }

    @Test
    fun offlineUnloadHidesCargoEvenWhenCachedAssignmentStillSaysItIsLoaded() {
        val cached = assignment("A", version = 5, trips = listOf(trip("A-t1", 1).copy(
            cargoInVehicle = true,
            nextStage = EventTypes.RAZGRUZILSYA
        )))
        val before = assignmentState(cached, emptyList()).trips.single()
        assertTrue(before.cargoInVehicle)

        val unload = event("A", EventTypes.RAZGRUZILSYA, "A-t1", version = 5)
        val after = assignmentState(cached, listOf(unload)).trips.single()
        assertTrue(after.isCompleted)
        assertFalse(after.cargoInVehicle)
    }

    @Test
    fun dispatcherCompletedTripIsResolvedWithoutLocalUnloadEvent() {
        val state = assignmentState(
            assignment("A", trips = listOf(trip("A-t1", 1).copy(
                status = STATUS_ASSIGNED,
                nextStage = "",
                stages = TripStagesDto(unloaded = "2026-11-11T12:00:00+03:00"),
                cargoInVehicle = true
            ))),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )
        assertTrue(state.trips.single().isCompleted)
        assertTrue(state.trips.single().isResolved)
        assertFalse(state.trips.single().cargoInVehicle)
        assertNull(state.trips.single().nextAction)
    }

    @Test
    fun newArrivalAfterRerouteAdvancesToUnloading() {
        val events = listOf(
            event("A", EventTypes.PRIBYL_NA_POGRUZKU, "A-t1"),
            event("A", EventTypes.ZAGRUZILSYA_V_PUT, "A-t1"),
            event("A", EventTypes.PRIBYL_NA_RAZGRUZKU, "A-t1"),
            event("A", EventTypes.SRYV, "A-t1", sent = true),
            event("A", EventTypes.PRIBYL_NA_RAZGRUZKU, "A-t1", version = 2)
        )
        val state = assignmentState(assignment("A", version = 2, trips = listOf(trip("A-t1", 1, STATUS_ASSIGNED))), events)
        assertEquals(EventTypes.RAZGRUZILSYA, state.trips.single().nextAction)
    }

    @Test
    fun unknownAndFailedStatusesAreInactive() {
        val state = assignmentState(assignment("A", trips = listOf(trip("x", 1, "Сорвана"), trip("y", 2, "НовыйСтатус"))), emptyList())
        assertTrue(state.trips.all { it.isResolved })
        assertNull(state.activeTrip)
    }

    @Test
    fun mechanicCanCloseReplacementShiftWithoutDriverEndEvent() {
        val closed = assignmentState(
            assignment("A").copy(keysAccepted = true, shiftClosed = true),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )
        assertEquals(AssignmentPhase.FINISHED, closed.phase)
        assertFalse(closed.canMarkTrips)
        assertNull(currentAssignment(listOf(closed)))
    }

    @Test
    fun allTripsResolvedWhenCompletedButShiftWaitsForMedic() {
        val state = assignmentState(
            assignment("A"),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY)) +
                completeTrip("A", "A-t1") + completeTrip("A", "A-t2")
        )
        assertFalse(state.needsReacknowledge)
        assertTrue(state.allTripsResolved)
        assertEquals(AssignmentPhase.IN_SHIFT, state.phase)
        assertNull(state.activeTrip)
    }

    // Замена экипажа (1С): незавершённые рейсы старой разнарядки приходят
    // «Отменена», в том числе уже начатый — он закрыт, а не висит. Закрытие
    // смены приходит отдельно из 1С после подтверждения медика.
    @Test
    fun tripCancelledByDispatcherMidwayIsResolvedWhileShiftStaysOpen() {
        val assignment = assignment("A", version = 2, trips = listOf(trip("A-t1", 1), trip("A-t2", 2, "Отменена")))
        val state = assignmentState(
            assignment,
            listOf(
                event("A", EventTypes.OZNAKOMLENIE),
                event("A", EventTypes.NACHALO_SMENY),
                event("A", EventTypes.PRIBYL_NA_POGRUZKU, "A-t2")
            ) + completeTrip("A", "A-t1")
        )
        val cancelledTrip = state.trips.single { it.trip.id == "A-t2" }
        assertTrue(cancelledTrip.isResolved)
        assertNull(cancelledTrip.nextAction)
        assertEquals(AssignmentPhase.IN_SHIFT, state.phase)
        assertTrue(state.hasTripsCancelledByDispatcher)
        assertTrue(state.needsReacknowledge)
        assertTrue(state.allTripsResolved)
        assertEquals(AssignmentPhase.IN_SHIFT, assignmentState(assignment, listOf(event("A", EventTypes.OZNAKOMLENIE, version = 2), event("A", EventTypes.NACHALO_SMENY)) + completeTrip("A", "A-t1")).phase)
    }

    @Test
    fun legacyDriverEndEventStillMarksShiftFinished() {
        val assignment = assignment("A", version = 2, trips = listOf(trip("A-t1", 1, "Отменена"), trip("A-t2", 2, "Отменена")))
        val state = assignmentState(
            assignment,
            listOf(
                event("A", EventTypes.OZNAKOMLENIE),
                event("A", EventTypes.NACHALO_SMENY),
                event("A", EventTypes.OKONCHANIE_SMENY)
            )
        )
        assertEquals(AssignmentPhase.FINISHED, state.phase)
    }

    // Отмена одной ездки при оставшихся — смена продолжается как обычно.
    @Test
    fun singleTripCancelledKeepsShiftGoing() {
        val assignment = assignment("A", version = 2, trips = listOf(trip("A-t1", 1, "Отменена"), trip("A-t2", 2)))
        val state = assignmentState(
            assignment,
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )
        assertEquals(AssignmentPhase.IN_SHIFT, state.phase)
        assertEquals("A-t2", state.activeTrip?.trip?.id)
        assertFalse(state.allTripsResolved)
    }

    @Test
    fun assignmentCancelledBeforeShift() {
        val state = assignmentState(assignment("A", status = "Отменена"), listOf(event("A", EventTypes.OZNAKOMLENIE)))
        assertEquals(AssignmentPhase.CANCELLED, state.phase)
        assertFalse(state.canMarkTrips)
    }

    @Test
    fun assignmentCancelledDuringShiftWaitsForClosureFromOneC() {
        val state = assignmentState(
            assignment("A", status = "Отменена"),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )
        assertEquals(AssignmentPhase.IN_SHIFT, state.phase)
        assertTrue(state.cancelledByDispatcher)
        assertFalse(state.canMarkTrips)
        assertTrue(state.allTripsResolved)
    }

    @Test
    fun endedShiftIsFinished() {
        val state = assignmentState(
            assignment("A"),
            listOf(
                event("A", EventTypes.OZNAKOMLENIE),
                event("A", EventTypes.NACHALO_SMENY),
                event("A", EventTypes.OKONCHANIE_SMENY)
            )
        )
        assertEquals(AssignmentPhase.FINISHED, state.phase)
        assertFalse(state.canMarkTrips)
    }

    @Test
    fun undoneStepIsIgnored() {
        val state = assignmentState(
            assignment("A"),
            listOf(
                event("A", EventTypes.OZNAKOMLENIE),
                event("A", EventTypes.NACHALO_SMENY),
                event("A", EventTypes.PRIBYL_NA_POGRUZKU, "A-t1", cancelled = true)
            )
        )
        assertEquals(EventTypes.PRIBYL_NA_POGRUZKU, state.trips.first().nextAction)
    }

    @Test
    fun offlineTripStepsAdvanceFromLocallyQueuedEvents() {
        val tripId = "A-t1"
        val assignment = assignment("A", keysIssued = true).copy(shiftStarted = true)
        val types = EventTypes.TRIP_CYCLE
        for (completed in 0..types.size) {
            val localEvents = types.take(completed).map { event("A", it, tripId, sent = false) }
            val state = assignmentState(assignment, localEvents)
            assertEquals(types.getOrNull(completed), state.trips.first().nextAction)
            types.getOrNull(completed)?.let { assertTrue(state.canMarkTripStep(tripId, it)) }
        }
    }

    @Test
    fun currentIsAssignmentInShift() {
        val inShift = assignmentState(
            assignment("A", day = "2026-09-23"),
            listOf(event("A", EventTypes.OZNAKOMLENIE), event("A", EventTypes.NACHALO_SMENY))
        )
        val waiting = assignmentState(assignment("B", day = "2026-09-22"), emptyList())
        assertEquals("A", currentAssignment(listOf(waiting, inShift))?.id)
    }

    @Test
    fun currentIsEarliestWaitingWhenNoShift() {
        val later = assignmentState(assignment("B", day = "2026-09-23"), emptyList())
        val earlier = assignmentState(assignment("A", day = "2026-09-22"), emptyList())
        assertEquals("A", currentAssignment(listOf(later, earlier))?.id)
    }

    @Test
    fun finishedRemainsCurrentUntilMedicClosesShift() {
        val finished = assignmentState(
            assignment("A"),
            listOf(
                event("A", EventTypes.OZNAKOMLENIE),
                event("A", EventTypes.NACHALO_SMENY),
                event("A", EventTypes.OKONCHANIE_SMENY)
            )
        )
        val cancelled = assignmentState(assignment("B", status = "Отменена"), emptyList())
        assertEquals("A", currentAssignment(listOf(finished, cancelled))?.id)
        assertNull(currentAssignment(listOf(finished.copy(assignment = finished.assignment.copy(shiftClosed = true)), cancelled)))
    }

    // Замена экипажа: старая (незавершённые сняты) и новая пришли почти
    // разом. Текущей остаётся старая до закрытия её смены в 1С.
    @Test
    fun crewReplacementKeepsOldCurrentUntilOneCClosesShift() {
        val old = assignment("OLD", version = 2, trips = listOf(trip("OLD-t1", 1), trip("OLD-t2", 2, "Отменена")))
        val new = assignment("NEW", trips = listOf(trip("NEW-t1", 1)))
        val oldEvents = listOf(event("OLD", EventTypes.OZNAKOMLENIE), event("OLD", EventTypes.NACHALO_SMENY)) +
            completeTrip("OLD", "OLD-t1")

        val before = listOf(assignmentState(old, oldEvents), assignmentState(new, emptyList()))
        assertEquals("OLD", currentAssignment(before)?.id)
        assertTrue(before.first().needsReacknowledge)

        val after = listOf(
            assignmentState(old.copy(shiftClosed = true), oldEvents),
            assignmentState(new, emptyList())
        )
        assertEquals("NEW", currentAssignment(after)?.id)
    }

    @Test
    fun sameDriverReplacementContinuesOnNewAssignmentWithoutNewStartEvent() {
        val old = assignmentState(
            assignment("OLD", status = STATUS_REPLACED, trips = listOf(trip("OLD-t1", 1, STATUS_CANCELLED)))
                .copy(replacement = AssignmentLinkDto("NEW", "37")),
            listOf(event("OLD", EventTypes.OZNAKOMLENIE), event("OLD", EventTypes.NACHALO_SMENY))
        )
        val newDto = assignment("NEW", keysIssued = false)
            .copy(basis = AssignmentLinkDto("OLD", "36"), shiftStarted = true)
        val waitingKeys = assignmentState(newDto, emptyList())
        assertEquals(AssignmentPhase.REPLACED, old.phase)
        assertFalse(old.canMarkTrips)
        assertEquals(AssignmentPhase.IN_SHIFT, waitingKeys.phase)
        assertFalse(waitingKeys.canStartShift)
        assertFalse(waitingKeys.canMarkTrips)
        assertEquals("NEW", currentAssignment(listOf(old, waitingKeys))?.id)

        val issued = assignmentState(newDto.copy(version = 2, keysIssued = true), emptyList())
        assertTrue(issued.canMarkTrips)
        assertEquals(EventTypes.PRIBYL_NA_POGRUZKU, issued.activeTrip?.nextAction)
        assertEquals("NEW", currentAssignment(listOf(issued, old))?.id)
    }

    @Test
    fun inheritedReplacementWinsWhenOldPacketIsDelayed() {
        val old = assignmentState(
            assignment("OLD"),
            listOf(event("OLD", EventTypes.NACHALO_SMENY))
        )
        val new = assignmentState(
            assignment("NEW", keysIssued = true)
                .copy(basis = AssignmentLinkDto("OLD", "36"), shiftStarted = true),
            emptyList()
        )
        assertEquals("NEW", currentAssignment(listOf(old, new))?.id)
    }

    @Test
    fun replacementLinkSelectsNewRouteButMissingStartFlagKeepsTripsLocked() {
        val old = assignmentState(
            assignment("OLD", status = STATUS_REPLACED)
                .copy(replacement = AssignmentLinkDto("NEW", "37")),
            listOf(event("OLD", EventTypes.NACHALO_SMENY))
        )
        val new = assignmentState(
            assignment("NEW", keysIssued = true).copy(basis = AssignmentLinkDto("OLD", "36")),
            emptyList()
        )
        assertEquals("NEW", currentAssignment(listOf(old, new))?.id)
        assertTrue(sameDriverReplacement(new, listOf(old, new)))
        assertEquals(AssignmentPhase.NEW, new.phase)
        assertFalse(new.canMarkTrips)
    }

    @Test
    fun differentDriverReplacementStillRequiresOwnStart() {
        val new = assignmentState(
            assignment("NEW", keysIssued = true).copy(basis = AssignmentLinkDto("OLD", "36")),
            emptyList()
        )
        assertEquals(AssignmentPhase.NEW, new.phase)
        assertFalse(new.canMarkTrips)
        val acknowledged = assignmentState(new.assignment, listOf(event("NEW", EventTypes.OZNAKOMLENIE)))
        assertEquals(AssignmentPhase.ACCEPTED, acknowledged.phase)
        assertTrue(acknowledged.canStartShift)
    }

    @Test
    fun oldDriverSeesReplacedAssignmentOnlyInHistoryUntilMedicClosesShift() {
        val oldDto = assignment("OLD", status = STATUS_REPLACED)
            .copy(replacement = AssignmentLinkDto("NEW", "37"))
        val waitingMedic = assignmentState(
            oldDto,
            listOf(event("OLD", EventTypes.NACHALO_SMENY))
        )
        val tomorrow = assignmentState(assignment("TOMORROW", day = "2026-09-23"), emptyList())
        assertNull(currentAssignment(listOf(waitingMedic)))
        assertEquals("TOMORROW", currentAssignment(listOf(waitingMedic, tomorrow))?.id)
        assertFalse(waitingMedic.canMarkTrips)

        val closed = assignmentState(oldDto.copy(shiftClosed = true), emptyList())
        assertEquals("TOMORROW", currentAssignment(listOf(closed, tomorrow))?.id)
    }

    @Test
    fun closedReplacementLinkCannotTakeOverNextShift() {
        val old = assignmentState(
            assignment("OLD", status = STATUS_REPLACED)
                .copy(replacement = AssignmentLinkDto("NEW", "37"), shiftClosed = true),
            emptyList()
        )
        val finishedReplacement = assignmentState(
            assignment("NEW").copy(basis = AssignmentLinkDto("OLD", "36"), shiftStarted = true, shiftClosed = true),
            emptyList()
        )
        val next = assignmentState(
            assignment("NEXT", day = "2026-09-23"),
            listOf(event("NEXT", EventTypes.NACHALO_SMENY))
        )
        assertEquals("NEXT", currentAssignment(listOf(old, finishedReplacement, next))?.id)
    }

}
