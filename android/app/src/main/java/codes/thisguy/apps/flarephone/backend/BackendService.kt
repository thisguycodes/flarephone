package codes.thisguy.apps.flarephone.backend

import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path

/** Retrofit mapping of docs/backend-api.yaml. Paths are relative to the `/v1/` base URL. */
internal interface BackendService {
    @POST("auth/google")
    suspend fun login(@Body request: LoginRequest): LoginResponse

    @POST("auth/renew")
    fun renewToken(@Body request: RenewRequest): Call<Unit>

    @POST("auth/logout")
    suspend fun logout()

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

    @POST("queue")
    suspend fun readQueue(@Body request: QueueRequest): QueuePage

    @POST("queue/confirm")
    suspend fun confirmQueue(@Body request: ConfirmRequest): ConfirmReply

    @POST("queue/adopt")
    suspend fun adoptQueues(@Body request: AdoptRequest)

    @GET("queue/{number}/files/{position}")
    suspend fun downloadFile(@Path("number") number: Long, @Path("position") position: Int): Response<ResponseBody>

    @PUT("messages/{messageId}")
    suspend fun sendMessage(@Path("messageId") messageId: String, @Body message: RequestBody): Receipt

    @POST("messages/read")
    suspend fun markRead(@Body request: ReadRequest): Receipt
}
