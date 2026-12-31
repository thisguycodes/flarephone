package codes.thisguy.apps.flarephone.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.UserManager
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.blockstore.Blockstore
import com.google.android.gms.auth.blockstore.BlockstoreClient
import com.google.android.gms.auth.blockstore.RetrieveBytesRequest
import com.google.android.gms.auth.blockstore.StoreBytesData
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tries, on a real phone and in a work profile, what the planned backup depends on: Google sign-in, the
 * app's hidden Drive folder (also from the background), and a passkey or Block Store as the home of its key.
 * To be removed once that is known. The log holds no account names, tokens or keys.
 */
class ProfileChecks : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { FlarephoneTheme { Surface(Modifier.fillMaxSize()) { Checks(this) } } }
    }
}

@Composable
private fun Checks(activity: Activity) {
    val scope = rememberCoroutineScope()
    var log by remember { mutableStateOf("") }
    var clientId by rememberSaveable { mutableStateOf("") }
    LifecycleResumeEffect(Unit) {
        log = CheckLog.read(activity)
        onPauseOrDispose {}
    }

    fun check(name: String, block: suspend () -> String) {
        scope.launch {
            CheckLog.run(activity, name, block)
            log = CheckLog.read(activity)
        }
    }

    val allowDrive = rememberLauncherForActivityResult(StartIntentSenderForResult()) { result ->
        check("Drive permission") {
            Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(result.data).describe()
        }
    }

    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SelectionContainer { Text(remember { installation(activity) }, style = MaterialTheme.typography.bodySmall) }
        OutlinedTextField(
            clientId, { clientId = it.trim() },
            Modifier.fillMaxWidth(),
            label = { Text("Web client ID") },
            singleLine = true,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { check("Google sign-in") { signIn(activity, clientId) } }, enabled = clientId.isNotEmpty()) {
                Text("1 Sign in")
            }
            Button(onClick = {
                check("Drive permission") {
                    val result = authorizeDrive(activity)
                    result.pendingIntent?.let { allowDrive.launch(IntentSenderRequest.Builder(it.intentSender).build()) }
                    result.describe()
                }
            }) { Text("2 Allow Drive") }
            Button(onClick = { check("Drive write and list") { writeAndList(activity) } }) { Text("3 Write to Drive") }
            Button(onClick = {
                check("Background checks") {
                    DriveCheckWorker.schedule(activity)
                    "planned after ${DriveCheckWorker.HOURS.joinToString()} hours; close the app"
                }
            }) { Text("4 Plan background checks") }
            Button(onClick = { check("Passkey create") { createPasskey(activity) } }) { Text("5 Create passkey") }
            Button(onClick = { check("Passkey key") { passkeyKey(activity) } }) { Text("6 Use passkey") }
            Button(onClick = { check("Block Store save") { saveToBlockStore(activity) } }) { Text("7 Save to Block Store") }
            Button(onClick = { check("Block Store read") { readBlockStore(activity) } }) { Text("8 Read Block Store") }
            Button(onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, installation(activity) + "\n\n" + log)
                activity.startActivity(Intent.createChooser(send, null))
            }) { Text("Share log") }
        }
        SelectionContainer { Text(log, style = MaterialTheme.typography.bodySmall) }
    }
}

private object CheckLog {
    private fun file(context: Context) = File(context.noBackupFilesDir, "profile-checks.txt")

    fun read(context: Context): String = file(context).takeIf { it.exists() }?.readText().orEmpty()

    /** Any failure is a result here. */
    suspend fun run(context: Context, name: String, block: suspend () -> String) {
        val result = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "FAILED ${e.javaClass.name}: ${e.message}"
        }
        withContext(Dispatchers.IO) {
            file(context).appendText("${LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)} $name: $result\n")
        }
    }
}

private fun installation(context: Context): String {
    val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val certificate = checkNotNull(info.signingInfo).apkContentsSigners.first().toByteArray()
    fun digest(algorithm: String) = MessageDigest.getInstance(algorithm).digest(certificate).joinToString(":") { "%02X".format(it) }
    return """
        Package: ${context.packageName}
        Version: ${info.versionName}
        Work profile: ${context.getSystemService(UserManager::class.java).isManagedProfile}
        SHA-1: ${digest("SHA-1")}
        SHA-256: ${digest("SHA-256")}
    """.trimIndent()
}

@SuppressLint("CredentialManagerMisuse") // Every exception ends up in the log.
private suspend fun signIn(activity: Activity, clientId: String): String {
    val request = GetCredentialRequest(listOf(GetSignInWithGoogleOption.Builder(clientId).build()))
    val credential = CredentialManager.create(activity).getCredential(activity, request).credential
    return "OK, token of ${GoogleIdTokenCredential.createFrom(credential.data).idToken.length} characters"
}

private suspend fun authorizeDrive(context: Context): AuthorizationResult = withContext(Dispatchers.IO) {
    val request = AuthorizationRequest.Builder()
        .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.appdata")))
        .build()
    Tasks.await(Identity.getAuthorizationClient(context).authorize(request))
}

private fun AuthorizationResult.describe() =
    if (hasResolution()) "Google asks the user" else "OK, token without a question: ${accessToken != null}"

private val http = OkHttpClient()

/** Writes one small file with a property and lists the folder, properties included. */
private suspend fun writeAndList(context: Context): String = withContext(Dispatchers.IO) {
    val token = authorizeDrive(context).accessToken ?: throw IOException("Google wants to ask the user")
    fun call(request: Request.Builder): JSONObject =
        http.newCall(request.header("Authorization", "Bearer $token").build()).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${body.take(400)}")
            JSONObject(body)
        }

    val name = "check-${LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)}"
    val metadata = JSONObject()
        .put("name", name)
        .put("parents", JSONArray(listOf("appDataFolder")))
        .put("appProperties", JSONObject().put("mac", "test"))
    val upload: RequestBody = MultipartBody.Builder()
        .setType("multipart/related".toMediaType())
        .addPart(metadata.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        .addPart("test".toRequestBody("application/octet-stream".toMediaType()))
        .build()
    call(Request.Builder().url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart").post(upload))

    val list = "https://www.googleapis.com/drive/v3/files".toHttpUrl().newBuilder()
        .addQueryParameter("spaces", "appDataFolder")
        .addQueryParameter("fields", "files(name,appProperties)")
        .addQueryParameter("pageSize", "1000")
        .build()
    val files = call(Request.Builder().url(list)).getJSONArray("files").let { all -> List(all.length(), all::getJSONObject) }
    "OK, wrote $name; ${files.size} files, ${files.count { it.has("appProperties") }} with properties, " +
        "oldest ${files.minOfOrNull { it.getString("name") }}"
}

/** The same Drive check with the app closed, up to more than a day later. */
class DriveCheckWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        CheckLog.run(applicationContext, "Background, ${inputData.getInt("hours", 0)} h") { writeAndList(applicationContext) }
        return Result.success()
    }

    companion object {
        val HOURS = listOf(1, 12, 26)

        fun schedule(context: Context) = HOURS.forEach { hours ->
            val work = OneTimeWorkRequestBuilder<DriveCheckWorker>()
                .setInitialDelay(Duration.ofHours(hours.toLong()))
                .setInputData(workDataOf("hours" to hours))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("drive-check-$hours", ExistingWorkPolicy.REPLACE, work)
        }
    }
}

/** The website that vouches for this app in /.well-known/assetlinks.json. */
private const val PASSKEY_SITE = "thisguy.codes"

private fun ByteArray.base64Url() = Base64.encodeToString(this, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

private fun random(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes).base64Url()

/** Asks for the passkey's secret for a fixed input: the same on every phone if the passkey is the same. */
private fun prf() = JSONObject().put(
    "prf",
    JSONObject().put("eval", JSONObject().put("first", MessageDigest.getInstance("SHA-256").digest("flarephone check".toByteArray()).base64Url())),
)

private fun describePrf(responseJson: String): String {
    val prf = JSONObject(responseJson).optJSONObject("clientExtensionResults")?.optJSONObject("prf")
    val key = prf?.optJSONObject("results")?.optString("first").orEmpty()
    if (key.isEmpty()) return "passkey works, but gave no key (prf: ${prf != null}, enabled: ${prf?.opt("enabled")})"
    return "OK, fingerprint of the key ${key.toByteArray().fingerprint()}"
}

/** Tells two keys apart without showing them. */
private fun ByteArray.fingerprint() =
    MessageDigest.getInstance("SHA-256").digest(this).take(4).joinToString("") { "%02x".format(it) }

private suspend fun saveToBlockStore(context: Context): String = withContext(Dispatchers.IO) {
    val client = Blockstore.getClient(context)
    val key = ByteArray(32).also(SecureRandom()::nextBytes)
    val endToEnd = Tasks.await(client.isEndToEndEncryptionAvailable)
    Tasks.await(client.storeBytes(StoreBytesData.Builder().setBytes(key).setShouldBackupToCloud(true).build()))
    "OK, fingerprint of the key ${key.fingerprint()}, end-to-end encryption available: $endToEnd"
}

private suspend fun readBlockStore(context: Context): String = withContext(Dispatchers.IO) {
    val key = BlockstoreClient.DEFAULT_BYTES_DATA_KEY
    val request = RetrieveBytesRequest.Builder().setKeys(listOf(key)).build()
    val data = Tasks.await(Blockstore.getClient(context).retrieveBytes(request)).blockstoreDataMap[key]
    if (data == null) "nothing there" else "OK, fingerprint of the key ${data.bytes.fingerprint()}"
}

@SuppressLint("CredentialManagerMisuse")
private suspend fun createPasskey(activity: Activity): String {
    val options = JSONObject()
        .put("challenge", random(32))
        .put("rp", JSONObject().put("id", PASSKEY_SITE).put("name", "Flarephone"))
        .put("user", JSONObject().put("id", random(16)).put("name", "Flarephone check").put("displayName", "Flarephone check"))
        .put("pubKeyCredParams", JSONArray().put(JSONObject().put("type", "public-key").put("alg", -7)))
        .put("authenticatorSelection", JSONObject().put("residentKey", "required").put("userVerification", "required"))
        .put("extensions", prf())
    val response = CredentialManager.create(activity)
        .createCredential(activity, CreatePublicKeyCredentialRequest(options.toString()))
    return describePrf((response as CreatePublicKeyCredentialResponse).registrationResponseJson)
}

@SuppressLint("CredentialManagerMisuse")
private suspend fun passkeyKey(activity: Activity): String {
    val options = JSONObject()
        .put("challenge", random(32))
        .put("rpId", PASSKEY_SITE)
        .put("userVerification", "required")
        .put("extensions", prf())
    val request = GetCredentialRequest(listOf(GetPublicKeyCredentialOption(options.toString())))
    val credential = CredentialManager.create(activity).getCredential(activity, request).credential
    return describePrf((credential as PublicKeyCredential).authenticationResponseJson)
}
