package codes.thisguy.apps.flarephone.backend

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity as GoogleIdentity
import com.google.android.gms.auth.blockstore.Blockstore
import com.google.android.gms.auth.blockstore.RetrieveBytesRequest
import com.google.android.gms.auth.blockstore.StoreBytesData
import com.google.android.gms.common.api.Scope
import java.io.IOException

/** prod flavor: Google Drive for the backup, Block Store for its key. */
object BackupModule {
    fun keys(context: Context): BackupKeys = BlockStoreKeys(context)

    /** [owner] is the address of the signed-in user. */
    fun drive(context: Context, owner: suspend () -> String): DriveFiles = HttpDriveFiles(GoogleDriveAccess(context, owner))
}

private class BlockStoreKeys(context: Context) : BackupKeys {
    private val store = Blockstore.getClient(context)

    override suspend fun endToEnd(): Boolean = store.isEndToEndEncryptionAvailable.result()

    override suspend fun read(owner: String): ByteArray? {
        val request = RetrieveBytesRequest.Builder().setKeys(listOf(nameFor(owner))).build()
        return store.retrieveBytes(request).result().blockstoreDataMap[nameFor(owner)]?.bytes
    }

    override suspend fun save(owner: String, key: ByteArray, cloud: Boolean) {
        val data = StoreBytesData.Builder().setKey(nameFor(owner)).setBytes(key).setShouldBackupToCloud(cloud).build()
        store.storeBytes(data).result()
    }

    /** Two people can use one phone after each other. */
    private fun nameFor(owner: String) = "backup-key/$owner"
}

private class GoogleDriveAccess(context: Context, private val owner: suspend () -> String) : DriveAccess {
    private val client = GoogleIdentity.getAuthorizationClient(context)

    override suspend fun permission(email: String): PendingIntent? = authorize(email).let { if (it.hasResolution()) it.pendingIntent else null }

    override suspend fun token(): String {
        val result = authorize(owner())
        if (result.hasResolution()) throw DriveNotAllowedException()
        return result.accessToken ?: throw IOException("no access token")
    }

    override suspend fun forget(token: String) {
        client.clearToken(ClearTokenRequest.builder().setToken(token).build()).result()
    }

    private suspend fun authorize(email: String): AuthorizationResult {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.appdata")))
            .setAccount(Account(email, "com.google"))
            .build()
        return client.authorize(request).result()
    }
}
