package codes.thisguy.apps.flarephone

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.FullBackupDataOutput
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.PhoneDatabase
import codes.thisguy.apps.flarephone.data.PlainData
import codes.thisguy.apps.flarephone.data.merge
import codes.thisguy.apps.flarephone.data.openMessages
import kotlinx.coroutines.runBlocking

/**
 * Gives the history to a new phone when Android sets it up from this one. The keys stay here, so the database goes out in plain
 * text, straight to that phone; [PlainData] takes it over there. Which files go is in res/xml/data_extraction_rules.xml.
 */
class CopyAgent : BackupAgent() {
    override fun onFullBackup(data: FullBackupDataOutput) {
        if (data.transportFlags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0) giveCopy(this, AndroidEncryption) { super.onFullBackup(data) }
    }

    // Only for key-value backups, which the app does not have.
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput?, newState: ParcelFileDescriptor?) = Unit
    override fun onRestore(data: BackupDataInput?, appVersionCode: Int, newState: ParcelFileDescriptor?) = Unit
}

/**
 * Has [send] read the files. Gives nothing while the phone is locked. Android may call it in the running app, or without it, and
 * twice, the first time only to measure.
 */
internal fun giveCopy(context: Context, encryption: Encryption, send: () -> Unit) {
    // The app has not taken it over yet: it goes as it is.
    if (PlainData.isThere(context)) return send()
    // Nobody has signed in. Nothing is to be made here.
    if (listOf(AppDatabase.NAME, PhoneDatabase.NAME).any { !context.getDatabasePath(it).exists() }) return
    val db = openMessages(context, encryption) ?: return
    val phone = PhoneDatabase.open(context, encryption)
    val copy = PlainData.open(context, PlainData.COPY)
    try {
        runBlocking {
            // What came while the phone was locked. The backend does not have it any more.
            merge(db, phone.waitingDao().all())
            copy.copyFrom(db, phone)
        }
        copy.close()
        send()
    } finally {
        copy.close()
        context.deleteDatabase(PlainData.COPY)
        phone.close()
        db.close()
    }
}

private suspend fun AppDatabase.copyFrom(db: AppDatabase, phone: PhoneDatabase) = withTransaction {
    phone.stateDao().get()?.let { stateDao().save(it) }
    var last = ""
    while (true) {
        val page = db.messageDao().page(after = last, limit = 100).ifEmpty { break }
        page.forEach { messageDao().upsert(it) }
        last = page.last().id
    }
    db.callDao().starts().forEach { callDao().insertStart(it) }
    db.callDao().ends().forEach { callDao().insertEnd(it) }
}
