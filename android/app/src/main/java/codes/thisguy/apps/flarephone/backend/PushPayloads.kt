package codes.thisguy.apps.flarephone.backend

import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What the data key [DATA_KEY] of an FCM message holds, encrypted (docs/backend-api.yaml). */
@Serializable
sealed interface PushPayload {
    /** Sent with high priority as soon as the backend knows the caller. */
    @Serializable
    @SerialName("incoming_call")
    data class IncomingCall(
        val callId: String,
        val lineId: String,
        /** Empty if the caller ID is withheld. */
        val from: String,
    ) : PushPayload

    /** Something new in GET /changes. */
    @Serializable
    @SerialName("changes")
    data object Changes : PushPayload

    companion object {
        const val DATA_KEY = "payload"
        const val CIPHER = "AES/GCM/NoPadding"
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128

        /** [pushKey] and [payload] are base64; [payload] is the nonce, the ciphertext and the tag. */
        @Throws(GeneralSecurityException::class, IllegalArgumentException::class)
        fun decrypt(payload: String, pushKey: String): PushPayload {
            val bytes = Base64.getDecoder().decode(payload)
            val cipher = Cipher.getInstance(CIPHER)
            val nonce = GCMParameterSpec(TAG_BITS, bytes, 0, NONCE_BYTES)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(Base64.getDecoder().decode(pushKey), "AES"), nonce)
            val json = cipher.doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES).decodeToString()
            return BackendJson.decodeFromString(serializer(), json)
        }
    }
}
