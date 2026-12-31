package codes.thisguy.apps.flarephone.backend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/** [BackendApi] over HTTP; every failure surfaces as [BackendException]. Build with [create]. */
class RetrofitBackendApi internal constructor(
    private val service: BackendService,
    private val eventsSocket: CallEventsSocket,
    private val baseUrl: HttpUrl,
) : BackendApi {

    override suspend fun login(request: LoginRequest): LoginResponse = call { service.login(request) }

    override suspend fun logout() = call { service.logout() }

    override suspend fun getAccount(): Account = call { service.getAccount() }

    override suspend fun registerDevice(installationId: String) = call { service.registerDevice(installationId) }

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): CallInfo =
        call { service.placeCall(callId, request) }

    override suspend fun getCall(callId: String): CallInfo = call { service.getCall(callId) }

    override suspend fun offerMedia(callId: String, request: MediaOfferRequest): MediaAnswerResponse =
        call { service.offerMedia(callId, request) }

    override suspend fun renegotiateMedia(callId: String, request: RenegotiateRequest) =
        call { service.renegotiateMedia(callId, request) }

    override suspend fun answerCall(callId: String): CallInfo = call { service.answerCall(callId) }

    override suspend fun declineCall(callId: String, request: DeclineRequest) =
        call { service.declineCall(callId, request) }

    override suspend fun hangupCall(callId: String) = call { service.hangupCall(callId) }

    override suspend fun sendDtmf(callId: String, request: DtmfRequest) = call { service.sendDtmf(callId, request) }

    override fun callEvents(callId: String): Flow<CallEvent> = eventsSocket.events(callId)

    override suspend fun getChanges(since: String?): ChangesPage = call { service.getChanges(since) }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>) = call {
        val json = BackendJson.encodeToString(request).toRequestBody(JSON)
        val body = if (files.isEmpty()) {
            json
        } else {
            MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("message", null, json).apply {
                files.forEach {
                    addFormDataPart("file", it.fileName ?: "attachment", it.file.asRequestBody(it.contentType.toMediaTypeOrNull()))
                }
            }.build()
        }
        service.sendMessage(messageId, body)
    }

    override fun mediaUrl(mediaId: String): String =
        baseUrl.newBuilder().addPathSegment("media").addPathSegment(mediaId).build().toString()

    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw e.toBackendException()
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * @param baseUrl the `/v1/` root of the backend; a trailing slash is added if missing.
         * @param client see [backendClient].
         */
        fun create(baseUrl: String, client: OkHttpClient): RetrofitBackendApi {
            val root = (if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/").toHttpUrl()
            val service = Retrofit.Builder()
                .baseUrl(root)
                .client(client)
                .addConverterFactory(BackendJson.asConverterFactory(JSON))
                .build()
                .create(BackendService::class.java)
            return RetrofitBackendApi(service, CallEventsSocket(client, root), root)
        }
    }
}
