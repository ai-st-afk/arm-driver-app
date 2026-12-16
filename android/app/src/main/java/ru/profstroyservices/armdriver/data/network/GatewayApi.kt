package ru.profstroyservices.armdriver.data.network

import okhttp3.MultipartBody
import okhttp3.RequestBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Path
import retrofit2.http.Query
import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticAck
import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticBatch

interface GatewayApi {

    @POST("api/mobile/installation")
    suspend fun reportInstallation(@Body report: InstallationReport)

    @GET("api/support/installations")
    suspend fun getSupportInstallations(@Header("Authorization") authorization: String): SupportInstallationsDto

    @POST("api/mobile/diagnostics")
    suspend fun uploadDiagnostics(@Body batch: DiagnosticBatch): DiagnosticAck

    @GET("api/support/assignments")
    suspend fun findSupportAssignments(
        @Header("Authorization") authorization: String,
        @Query("q") query: String
    ): SupportAssignmentsDto

    @GET("api/support/assignment")
    suspend fun getSupportAssignment(
        @Header("Authorization") authorization: String,
        @Query("assignment_id") assignmentId: String
    ): SupportSnapshotDto

    @Headers("X-Client-Capabilities: trainee-view,loading-task-view,additional-driver-view,work-intervals")
    @GET("api/mobile/assignments")
    suspend fun getAssignments(@Query("driver_id") driverId: String): AssignmentsListResponse

    @Headers("X-Client-Capabilities: trainee-view,loading-task-view,additional-driver-view,work-intervals")
    @GET("api/mobile/assignments/{id}")
    suspend fun getAssignment(@Path("id") id: String, @Query("driver_id") driverId: String): AssignmentDto

    @Headers("X-Client-Capabilities: additional-driver-view")
    @POST("api/mobile/devices")
    suspend fun registerDevice(@Body request: DeviceRequest): DeviceResponse

    @POST("api/mobile/events")
    suspend fun sendEvents(@Body request: EventsRequest): EventsResponse

    @GET("api/mobile/events/{id}/result")
    suspend fun getWorkResult(@Path("id") id: String): WorkResultDto

    @Multipart
    @POST("api/mobile/documents")
    suspend fun uploadDocument(
        @Part("photo_id") photoId: RequestBody,
        @Part("driver_id") driverId: RequestBody,
        @Part("assignment_id") assignmentId: RequestBody,
        @Part("trip_id") tripId: RequestBody?,
        @Part("comment") comment: RequestBody?,
        @Part("taken_at") takenAt: RequestBody?,
        // null — часть не отправляется (фото из версий до 0.8.0).
        @Part("event_id") eventId: RequestBody?,
        @Part("kind") kind: RequestBody?,
        @Part photo: MultipartBody.Part
    ): DocumentUploadResponse

    @Headers("X-Client-Capabilities: trainee-view,additional-driver-view")
    @GET("api/mobile/drivers/{id}")
    suspend fun getDriver(@Path("id") id: String): DriverDto

    // Сам APK качается не через Retrofit, а потоком с докачкой — см. AppUpdater.
    @GET("api/mobile/app/latest")
    suspend fun latestApp(): AppReleaseDto

}
