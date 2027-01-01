package codes.thisguy.apps.flarephone.backend

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialException
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** prod flavor: passkeys in the password manager that the user has chosen, through Android's Credential Manager. */
object AndroidPasskeys : Passkeys {
    private const val TAG = "AndroidPasskeys"

    override suspend fun create(activity: Context, userName: String): String {
        val request = CreatePublicKeyCredentialRequest(PasskeyJson.creation(userName).toString())
        val response = try {
            CredentialManager.create(activity).createCredential(activity, request)
        } catch (e: CreateCredentialException) {
            Log.w(TAG, "No new passkey", e)
            throw PasskeyException(e.message ?: e.type)
        }
        return PasskeyJson.idOf((response as CreatePublicKeyCredentialResponse).registrationResponseJson) ?: throw PasskeyException(null)
    }

    @SuppressLint("CredentialManagerMisuse") // Wants NoCredentialException handled on its own.
    override suspend fun secret(activity: Context, ids: List<String>): PasskeySecret {
        val request = GetCredentialRequest(listOf(GetPublicKeyCredentialOption(PasskeyJson.request(ids).toString())))
        val credential = try {
            CredentialManager.create(activity).getCredential(activity, request).credential
        } catch (e: GetCredentialException) {
            Log.w(TAG, "No passkey", e)
            throw PasskeyException(e.message ?: e.type)
        }
        return PasskeyJson.secretOf((credential as PublicKeyCredential).authenticationResponseJson) ?: throw PasskeyException(null)
    }
}

/**
 * The JSON of WebAuthn Level 3 (sections 5.1.8, 5.1.9 and 10.1.4). Its extension "prf" makes the secret from the
 * passkey and [SALT]. No server checks the answers, so the challenge is only there because it has to be.
 */
internal object PasskeyJson {
    /** The website that vouches for this app in /.well-known/assetlinks.json. */
    private const val SITE = "flarephone.app"

    /** 32 bytes. With another one, every passkey would have another secret. */
    private val SALT = "flarephone/backup-key/passkey/01".toByteArray()

    @Serializable
    private class Response(val id: String, val clientExtensionResults: Extensions = Extensions())

    @Serializable
    private class Extensions(val prf: Prf? = null)

    @Serializable
    private class Prf(val results: Results? = null)

    @Serializable
    private class Results(val first: String? = null)

    fun creation(userName: String): JsonObject = buildJsonObject {
        put("challenge", random(32))
        putJsonObject("rp") {
            put("id", SITE)
            put("name", "Flarephone")
        }
        putJsonObject("user") {
            // A second passkey for the same user id would take the place of the first.
            put("id", random(16))
            put("name", userName)
            put("displayName", userName)
        }
        putJsonArray("pubKeyCredParams") {
            addJsonObject {
                put("type", "public-key")
                put("alg", -7)
            }
        }
        putJsonObject("authenticatorSelection") {
            put("requireResidentKey", true)
            put("residentKey", "required")
            put("userVerification", "required")
        }
        put("attestation", "none")
        putPrf()
    }

    fun request(ids: List<String>): JsonObject = buildJsonObject {
        put("challenge", random(32))
        put("rpId", SITE)
        putJsonArray("allowCredentials") {
            ids.forEach {
                addJsonObject {
                    put("type", "public-key")
                    put("id", it)
                }
            }
        }
        put("userVerification", "required")
        putPrf()
    }

    fun idOf(response: String): String? = read(response) { it.id }

    /** Null if the passkey has none. */
    fun secretOf(response: String): PasskeySecret? = read(response) { answer ->
        val secret = answer.clientExtensionResults.prf?.results?.first?.let(Base64.getUrlDecoder()::decode)
        if (secret?.size == 32) PasskeySecret(answer.id, secret) else null
    }

    /** Null if [response] is not what WebAuthn says. Not logged: the exception can quote the secret. */
    private fun <T> read(response: String, get: (Response) -> T?): T? = try {
        get(BackendJson.decodeFromString<Response>(response))
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun JsonObjectBuilder.putPrf() = putJsonObject("extensions") {
        putJsonObject("prf") { putJsonObject("eval") { put("first", SALT.base64Url()) } }
    }

    private fun random(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes).base64Url()

    private fun ByteArray.base64Url() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
}
