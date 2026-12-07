package ru.profstroyservices.armdriver.data.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SupportAssignmentsDto(val assignments: List<SupportAssignmentDto>)

@Serializable
data class SupportAssignmentDto(
    val id: String,
    val number: String,
    @SerialName("driver_name") val driverName: String,
    @SerialName("departure_day") val departureDay: String,
    val plate: String
)

@Serializable
data class SupportSnapshotDto(
    val assignment: SupportAssignmentDto,
    val status: String,
    val version: Int,
    @SerialName("keys_issued") val keysIssued: Boolean,
    @SerialName("shift_started") val shiftStarted: Boolean,
    @SerialName("shift_closed") val shiftClosed: Boolean,
    @SerialName("keys_photos") val keysPhotos: Int,
    @SerialName("medic_photos") val medicPhotos: Int,
    val trips: List<SupportTripDto>,
    val devices: List<SupportDeviceDto>
)

@Serializable
data class SupportTripDto(
    val order: Int,
    val status: String,
    val stages: TripStagesDto? = null,
    @SerialName("next_stage") val nextStage: String? = null
)

@Serializable
data class SupportDeviceDto(
    @SerialName("device_id") val deviceId: String,
    val version: String,
    @SerialName("last_seen") val lastSeen: String,
    val actions: List<SupportActionDto>
)

@Serializable
data class SupportActionDto(
    val time: String,
    val action: String,
    val kind: String = "",
    val reason: String = "",
    val stage: String = ""
)
