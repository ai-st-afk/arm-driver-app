package ru.profstroyservices.armdriver.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.profstroyservices.armdriver.data.db.toAssignmentDto
import ru.profstroyservices.armdriver.data.db.toEntity
import ru.profstroyservices.armdriver.data.network.AssignmentDto
import ru.profstroyservices.armdriver.data.network.AssignmentLinkDto
import ru.profstroyservices.armdriver.data.network.PersonDto
import ru.profstroyservices.armdriver.data.network.PointDto
import ru.profstroyservices.armdriver.data.network.TripDto
import ru.profstroyservices.armdriver.data.network.TripStagesDto
import ru.profstroyservices.armdriver.data.network.VehicleDto

class AssignmentCacheTest {
    private val assignment = AssignmentDto(
        id = "assignment", version = 2, departureDay = "2026-10-16", status = "Активна",
        driver = PersonDto("driver"), vehicle = VehicleDto("vehicle"),
        trips = listOf(TripDto("trip", 1, "Активна", loadPoint = PointDto(), unloadPoint = PointDto()))
    )

    @Test
    fun `same or older version does not write or rebuild cached assignment`() {
        val cached = assignment.toEntity("driver", 100)
        assertNull(updatedAssignment(assignment, cached, "driver", 200))
        assertNull(updatedAssignment(assignment.copy(version = 1), cached, "driver", 200))
        assertNull(updatedAssignment(assignment.copy(keysIssued = true), cached, "driver", 200))
    }

    @Test
    fun `driver comments persist by trip and clear without acknowledging again`() {
        val first = assignment.trips.single().copy(driverComment = "Заезд через КПП № 2")
        val second = first.copy(id = "other", order = 2, driverComment = "Позвонить прорабу")
        val initial = assignment.copy(trips = listOf(first, second))
        val cached = initial.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        assertEquals(initial, cached.toAssignmentDto())

        val revised = initial.copy(version = 3, trips = listOf(
            first.copy(driverComment = "Заезд через КПП № 3"), second.copy(driverComment = null)
        ))
        val updated = updatedAssignment(revised, cached, "driver", 200)!!
        assertEquals(revised, updated.toAssignmentDto())
        assertEquals(2, updated.ackRequiredVersion)
        assertNull(updatedAssignment(initial, updated, "driver", 300))
        assertNull(updatedAssignment(initial.copy(version = 3), updated, "driver", 300))
        assertTrue(isTrivialKeysVersionBump(initial, revised.copy(keysIssued = true)))
        assertEquals(false, isTrivialKeysVersionBump(initial, revised))
        val rerouted = revised.copy(trips = listOf(
            revised.trips.first().copy(unloadPoint = PointDto(address = "Другая площадка")),
            revised.trips.last()
        ))
        assertEquals(3, updatedAssignment(rerouted, cached, "driver", 400)!!.ackRequiredVersion)
    }

    @Test
    fun `photo recovery updates only its marker without a new route version`() {
        val issued = assignment.copy(keysIssued = true, keysIssuedAt = "2026-10-16T08:00:00+03:00")
        val cached = issued.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val confirmation = issued.copy(vehicleKeysPhotosConfirmed = true, status = "Changed")
        val updated = updatedAssignment(confirmation, cached, "driver", 200)!!
        assertEquals(issued.copy(vehicleKeysPhotosConfirmed = true), updated.toAssignmentDto())
        assertEquals(cached, updated.copy(assignmentJson = cached.assignmentJson))
        assertNull(updatedAssignment(confirmation.copy(version = 1), cached, "driver", 200))
        assertNull(updatedAssignment(confirmation.copy(keysIssuedAt = "2026-10-16T09:00:00+03:00"), cached, "driver", 200))
        assertNull(updatedAssignment(confirmation.copy(driver = PersonDto("other")), cached, "driver", 200))
        assertEquals(issued, updatedAssignment(issued, updated, "driver", 300)!!.toAssignmentDto())
        val afterMedic = issued.copy(vehicleKeysPhotosConfirmed = true, vehicleMedicPhotosConfirmed = true)
        assertEquals(afterMedic, updatedAssignment(afterMedic, updated, "driver", 400)!!.toAssignmentDto())
        assertNull(updatedAssignment(afterMedic.copy(vehicle = VehicleDto("another")), updated, "driver", 400))
    }

    @Test
    fun `new keys version is applied and vanished trips remain visible`() {
        val fresh = assignment.copy(version = 3, keysIssued = true, trips = emptyList())
        val result = updatedAssignment(fresh, assignment.toEntity("driver", 100), "driver", 200)!!
        val decoded = result.toAssignmentDto()
        assertEquals(true, decoded.keysIssued)
        assertEquals(3, decoded.version)
        assertEquals(200L, result.updatedAt)
        assertEquals("trip", decoded.trips.single().id)
        assertEquals(STATUS_CANCELLED, decoded.trips.single().status)
    }

    @Test
    fun `mechanic and medic flags do not require new acknowledgement`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val fresh = assignment.copy(version = 3, keysAccepted = true, shiftClosed = true)
        val result = updatedAssignment(fresh, old, "driver", 200)!!
        assertEquals(2, result.ackRequiredVersion)
    }

    @Test
    fun `adding trainee does not require driver to acknowledge route again`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val fresh = assignment.copy(version = 3, trainee = PersonDto("trainee", "Петров Пётр"))
        val result = updatedAssignment(fresh, old, "driver", 200)!!
        assertEquals(2, result.ackRequiredVersion)
        assertEquals("trainee", result.toAssignmentDto().trainee?.id)
    }

    @Test
    fun `participant changes preserve acknowledgement and route changes still require it`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val withParticipant = assignment.copy(version = 3, additionalDrivers = listOf(PersonDto("participant")))
        val added = updatedAssignment(withParticipant, old, "driver", 200)!!
        assertEquals(2, added.ackRequiredVersion)
        assertEquals(listOf("participant"), added.toAssignmentDto().additionalDrivers.map { it.id })

        val removed = updatedAssignment(assignment.copy(version = 4), added, "driver", 300)!!
        assertEquals(2, removed.ackRequiredVersion)
        assertTrue(removed.toAssignmentDto().additionalDrivers.isEmpty())

        val newAddress = assignment.trips.single().copy(unloadPoint = PointDto(address = "Новый адрес"))
        val rerouted = updatedAssignment(withParticipant.copy(version = 5, trips = listOf(newAddress)), removed, "driver", 400)!!
        assertEquals(5, rerouted.ackRequiredVersion)
    }

    @Test
    fun `cancelled trip requires acknowledgement and changed unload point is retained`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val changed = assignment.trips.single().copy(status = STATUS_CANCELLED, cancelReason = "Клиент перенёс приёмку", unloadPoint = PointDto(address = "Окуни"))
        val result = updatedAssignment(assignment.copy(version = 3, trips = listOf(changed)), old, "driver", 200)!!
        assertEquals(3, result.ackRequiredVersion)
        assertTrue("trip" in result.changedUnloadTripIds)
        assertEquals("Клиент перенёс приёмку", result.toAssignmentDto().trips.single().cancelReason)
    }

    @Test
    fun `rerouted failed trip requires acknowledgement`() {
        val failed = assignment.copy(trips = listOf(assignment.trips.single().copy(status = STATUS_FAILED, cancelReason = "Поломка")))
            .toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val returned = assignment.copy(version = 3, trips = listOf(assignment.trips.single().copy(
            status = STATUS_ASSIGNED, unloadPoint = PointDto(address = "Новый адрес")
        )))
        val result = updatedAssignment(returned, failed, "driver", 200)!!
        assertEquals(3, result.ackRequiredVersion)
        assertTrue("trip" in result.changedUnloadTripIds)
    }

    @Test
    fun `failed status and reason alone do not require acknowledgement`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val failed = assignment.copy(version = 3, trips = listOf(assignment.trips.single().copy(
            status = STATUS_FAILED, cancelReason = "Клиент не принимает"
        )))
        assertEquals(2, updatedAssignment(failed, old, "driver", 200)!!.ackRequiredVersion)
    }

    @Test
    fun `inherited start and replacement links survive cache without new acknowledgement`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val inherited = assignment.copy(
            version = 3,
            shiftStarted = true,
            basis = AssignmentLinkDto("previous", "36"),
            replacement = AssignmentLinkDto("next", "38")
        )
        val result = updatedAssignment(inherited, old, "driver", 200)!!
        assertEquals(2, result.ackRequiredVersion)
        assertEquals(true, result.toAssignmentDto().shiftStarted)
        assertEquals("previous", result.toAssignmentDto().basis?.id)
        assertEquals("next", result.toAssignmentDto().replacement?.id)
    }

    @Test
    fun `v14 stage progress and cargo flag do not require new acknowledgement`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val progressed = assignment.copy(
            version = 3,
            shiftStartedAt = "2026-10-16T07:30:00+03:00",
            trips = listOf(assignment.trips.single().copy(
                basisTripId = "old-trip",
                stages = TripStagesDto(
                    arrivedLoad = "2026-10-16T08:25:00+03:00",
                    loaded = "2026-10-16T08:50:00+03:00"
                ),
                cargoInVehicle = true,
                nextStage = EventTypes.PRIBYL_NA_RAZGRUZKU
            ))
        )
        val updated = updatedAssignment(progressed, old, "driver", 200)!!
        assertEquals(2, updated.ackRequiredVersion)
        assertEquals(EventTypes.PRIBYL_NA_RAZGRUZKU, updated.toAssignmentDto().trips.single().nextStage)
    }

    @Test
    fun `return to depot changes route and requires acknowledgement`() {
        val old = assignment.toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val returned = assignment.copy(version = 3, trips = listOf(assignment.trips.single().copy(
            returnToDepot = true,
            unloadPoint = PointDto(address = "Склад завода"),
            nextStage = EventTypes.PRIBYL_NA_RAZGRUZKU
        )))
        val updated = updatedAssignment(returned, old, "driver", 200)!!
        assertEquals(3, updated.ackRequiredVersion)
        assertEquals(true, updated.toAssignmentDto().trips.single().returnToDepot)
    }

    @Test
    fun `dispatcher completed unloading after refusal needs no acknowledgement`() {
        val failed = assignment.copy(trips = listOf(assignment.trips.single().copy(
            status = STATUS_FAILED, cancelReason = "Клиент не принял"
        ))).toEntity("driver", 100).copy(ackRequiredVersion = 2)
        val completed = assignment.copy(version = 3, trips = listOf(assignment.trips.single().copy(
            status = STATUS_ASSIGNED,
            stages = TripStagesDto(unloaded = "2026-11-11T12:00:00+03:00"),
            nextStage = ""
        )))
        val updated = updatedAssignment(completed, failed, "driver", 200)!!
        assertEquals(2, updated.ackRequiredVersion)
    }
}
