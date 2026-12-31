package codes.thisguy.apps.flarephone.backend

import okhttp3.RequestBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

/** Retrofit mapping of docs/backend-api.yaml. Paths are relative to the `/v1/` base URL. */
internal interface BackendService {
    @POST("auth/google")
    suspend fun login(@Body request: LoginRequest): LoginResponse

    @POST("auth/logout")
    suspend fun logout()

    @GET("account")
    suspend fun getAccount(): Account

    @PUT("devices/{installationId}")
    suspend fun registerDevice(@Path("installationId") installationId: String)

    @PUT("calls/{callId}")
    suspend fun placeCall(@Path("callId") callId: String, @Body request: PlaceCallRequest): SdpAnswer

    @POST("calls/{callId}/answer")
    suspend fun answerCall(@Path("callId") callId: String, @Body offer: SdpOffer): SdpAnswer

    @POST("calls/{callId}/media/answer")
    suspend fun answerMedia(@Path("callId") callId: String, @Body answer: SdpAnswer)

    @POST("calls/{callId}/hangup")
    suspend fun hangupCall(@Path("callId") callId: String, @Body request: HangupRequest)

    @POST("calls/{callId}/dtmf")
    suspend fun sendDtmf(@Path("callId") callId: String, @Body request: DtmfRequest)

    @GET("changes")
    suspend fun getChanges(@Query("since") since: String?): ChangesPage

    @PUT("messages/{messageId}")
    suspend fun sendMessage(@Path("messageId") messageId: String, @Body message: RequestBody)
}
