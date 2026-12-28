package codes.thisguy.apps.flarephone.backend

import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/** [BackendApi] over HTTP; every failure surfaces as [BackendException]. Build with [create]. */
class RetrofitBackendApi internal constructor(
    private val service: BackendService,
    private val eventsSocket: CallEventsSocket,
) : BackendApi {

    override suspend fun login(request: LoginRequest): LoginResponse = call { service.login(request) }

    override suspend fun logout() = call { service.logout() }

    override suspend fun getAccount(): Account = call { service.getAccount() }

    override suspend fun registerDevice(installationId: String, registration: DeviceRegistration) =
        call { service.registerDevice(installationId, registration) }

    override suspend fun getIceServers(): IceServersResponse = call { service.getIceServers() }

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

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest) =
        call { service.sendMessage(messageId, request) }

    override suspend fun markRead(messageId: String) = call { service.markRead(messageId) }

    override suspend fun uploadMedia(bytes: ByteArray, contentType: String, fileName: String?): MediaRef = call {
        val body = bytes.toRequestBody(contentType.toMediaTypeOrNull() ?: OCTET_STREAM)
        service.uploadMedia(MultipartBody.Part.createFormData("file", fileName ?: "attachment", body))
    }

    override suspend fun downloadMedia(mediaId: String): ByteArray = call {
        val body = service.downloadMedia(mediaId)
        withContext(Dispatchers.IO) { body.use { it.bytes() } }
    }

    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw e.toBackendException()
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        /**
         * @param baseUrl the `/v1/` root of the backend; a trailing slash is added if missing.
         * @param baseClient connection pool/dispatcher to build on (tests pass their own).
         */
        fun create(
            baseUrl: String,
            tokenStore: TokenStore,
            baseClient: OkHttpClient = OkHttpClient(),
            logging: Boolean = false,
        ): RetrofitBackendApi {
            val root = (if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/").toHttpUrl()
            val client = baseClient.newBuilder().apply {
                if (logging) {
                    addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
                }
                addInterceptor(AuthInterceptor(tokenStore))
                // Keeps the call event WebSocket alive through NATs and detects dead peers.
                pingInterval(20, TimeUnit.SECONDS)
            }.build()
            val service = Retrofit.Builder()
                .baseUrl(root)
                .client(client)
                .addConverterFactory(BackendJson.asConverterFactory(JSON))
                .build()
                .create(BackendService::class.java)
            return RetrofitBackendApi(service, CallEventsSocket(client, root))
        }
    }
}
