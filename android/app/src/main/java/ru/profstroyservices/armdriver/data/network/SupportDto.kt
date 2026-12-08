package ru.profstroyservices.armdriver.data.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SupportAssignmentsDto(val assignments: List<SupportAssignmentDto>)

@Serializable
data class InstallationReport(
    @SerialName("device_id") val deviceId: String,
    @SerialName("driver_id") val driverId: String?,
    @SerialName("package_name") val packageName: String,
    val version: String,
    @SerialName("version_code") val versionCode: Int,
    val manufacturer: String,
    val model: String,
    @SerialName("android_api") val androidApi: Int
)

@Serializable
data class SupportInstallationsDto(val channel: String, val installations: List<SupportInstallationDto>)

@Serializable
data class SupportInstallationDto(
    @SerialName("device_id") val deviceId: String,
    @SerialName("driver_id") val driverId: String? = null,
    @SerialName("driver_name") val driverName: String? = null,
    val version: String? = null,
    @SerialName("version_code") val versionCode: Int? = null,
    @SerialName("version_seen") val versionSeen: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    @SerialName("android_api") val androidApi: Int? = null,
    @SerialName("last_seen") val lastSeen: String
)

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
