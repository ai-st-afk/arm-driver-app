package ru.profstroyservices.armdriver.data.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class WorkIntervalDto(
    val id: String,
    val state: String,
    @SerialName("plan_start") val planStart: String? = null,
    @SerialName("plan_end") val planEnd: String? = null,
    @SerialName("actual_start") val actualStart: String? = null,
    @SerialName("actual_end") val actualEnd: String? = null
)

@Serializable
data class WorkActionDto(
    val kind: String,
    @SerialName("interval_id") val intervalId: String? = null,
    val allowed: Boolean = false,
    val reason: String? = null,
    @SerialName("reason_code") val reasonCode: String? = null
)

@Serializable
data class WorkResultDto(
    val eventId: String,
    val eventType: String,
    val status: String,
    val dispatchVersions: List<WorkDispatchVersionDto> = emptyList(),
    val error: WorkResultErrorDto? = null
)

@Serializable
data class WorkDispatchVersionDto(val dispatchId: String, val version: Int)

@Serializable
data class WorkResultErrorDto(val code: String = "", val message: String = "")
