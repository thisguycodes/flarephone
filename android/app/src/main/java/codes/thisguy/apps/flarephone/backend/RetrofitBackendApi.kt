package codes.thisguy.apps.flarephone.backend

import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/** [BackendApi] over HTTP; every failure surfaces as [BackendException]. Build with [create]. */
class RetrofitBackendApi internal constructor(
    private val service: BackendService,
    private val eventsSocket: CallEventsSocket,
) : BackendApi {

    override suspend fun login(request: LoginRequest): LoginResponse = call { service.login(request) }

    /** Not in OkHttp's queue: the requests that wait for the new token may take up all of its places. */
    override suspend fun renewToken(request: RenewRequest) = call {
        val response = withContext(Dispatchers.IO) { service.renewToken(request).execute() }
        if (!response.isSuccessful) throw HttpException(response)
    }

    override suspend fun logout() = call { service.logout() }

    override suspend fun publicKeys(): List<String> = call { service.publicKeys().publicKeys }

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): SdpAnswer =
        call { service.placeCall(callId, request) }

    override suspend fun answerCall(callId: String, offer: SdpOffer): SdpAnswer = call { service.answerCall(callId, offer) }

    override suspend fun answerMedia(callId: String, answer: SdpAnswer) = call { service.answerMedia(callId, answer) }

    override suspend fun hangupCall(callId: String, request: HangupRequest) = call { service.hangupCall(callId, request) }

    override suspend fun sendDtmf(callId: String, request: DtmfRequest) = call { service.sendDtmf(callId, request) }

    override fun callEvents(callId: String): Flow<CallEvent> = eventsSocket.events(callId)

    override suspend fun readQueue(request: QueueRequest): QueuePage = call { service.readQueue(request) }

    override suspend fun confirmQueue(request: ConfirmRequest): ConfirmReply = call { service.confirmQueue(request) }

    override suspend fun downloadFile(number: Long, position: Int, to: OutputStream) = call {
        val body = service.downloadFile(number, position)
        // It is read only now: a large one does not fit into memory.
        withContext(Dispatchers.IO) { body.use { it.byteStream().copyTo(to) } }
        Unit
    }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>): Receipt = call {
        val json = BackendJson.encodeToString(request).toRequestBody(JSON)
        val body = if (files.isEmpty()) {
            json
        } else {
            MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("message", null, json).apply {
                files.forEach { addFormDataPart("file", it.fileName ?: "attachment", it.toRequestBody()) }
            }.build()
        }
        service.sendMessage(messageId, body)
    }

    override suspend fun markRead(request: ReadRequest): Receipt = call { service.markRead(request) }

    private fun MessageFile.toRequestBody() = object : RequestBody() {
        override fun contentType() = contentType.toMediaTypeOrNull()
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            open().use { sink.writeAll(it.source()) }
        }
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
            return RetrofitBackendApi(service, CallEventsSocket(client, root))
        }
    }
}
