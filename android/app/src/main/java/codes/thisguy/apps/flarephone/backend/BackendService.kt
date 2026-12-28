package codes.thisguy.apps.flarephone.backend

import okhttp3.MultipartBody
import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Part
import retrofit2.http.Path
import retrofit2.http.Query

/** Retrofit mapping of docs/backend-api.yaml. Paths are relative to the `/v1/` base URL. */
internal interface BackendService {
    @POST("auth/login")
    suspend fun login(@Body request: LoginRequest): LoginResponse

    @POST("auth/logout")
    suspend fun logout()

    @GET("account")
    suspend fun getAccount(): Account

    @PUT("devices/{installationId}")
    suspend fun registerDevice(@Path("installationId") installationId: String, @Body registration: DeviceRegistration)

    @GET("rtc/ice-servers")
    suspend fun getIceServers(): IceServersResponse

    @PUT("calls/{callId}")
    suspend fun placeCall(@Path("callId") callId: String, @Body request: PlaceCallRequest): CallInfo

    @GET("calls/{callId}")
    suspend fun getCall(@Path("callId") callId: String): CallInfo

    @POST("calls/{callId}/media")
    suspend fun offerMedia(@Path("callId") callId: String, @Body request: MediaOfferRequest): MediaAnswerResponse

    @POST("calls/{callId}/media/renegotiate")
    suspend fun renegotiateMedia(@Path("callId") callId: String, @Body request: RenegotiateRequest)

    @POST("calls/{callId}/answer")
    suspend fun answerCall(@Path("callId") callId: String): CallInfo

    @POST("calls/{callId}/decline")
    suspend fun declineCall(@Path("callId") callId: String, @Body request: DeclineRequest)

    @POST("calls/{callId}/hangup")
    suspend fun hangupCall(@Path("callId") callId: String)

    @POST("calls/{callId}/dtmf")
    suspend fun sendDtmf(@Path("callId") callId: String, @Body request: DtmfRequest)

    @GET("changes")
    suspend fun getChanges(@Query("since") since: String?): ChangesPage

    @PUT("messages/{messageId}")
    suspend fun sendMessage(@Path("messageId") messageId: String, @Body request: SendMessageRequest)

    @POST("messages/{messageId}/read")
    suspend fun markRead(@Path("messageId") messageId: String)

    @Multipart
    @POST("media")
    suspend fun uploadMedia(@Part file: MultipartBody.Part): MediaRef

    @GET("media/{mediaId}")
    suspend fun downloadMedia(@Path("mediaId") mediaId: String): ResponseBody
}
