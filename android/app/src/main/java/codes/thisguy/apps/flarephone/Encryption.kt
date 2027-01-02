package codes.thisguy.apps.flarephone

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/** The keys in Android's Keystore. They never leave it, and each protects the files that are named with it. */
enum class KeystoreKey {
    /** Android refuses it while the phone is locked. It is for messages and the history of calls. */
    MAIN,
    /** Always usable: for what the phone needs to ring, and to receive and send while it is locked. */
    PUSH,
}

/** What the encryption gets from outside. The tests have a stand-in, because on a computer there is neither. */
interface Encryption {
    /** Made when it is first asked for. */
    fun key(key: KeystoreKey): SecretKey

    /** For databases that are encrypted with [password]. */
    fun databases(password: ByteArray): SupportSQLiteOpenHelper.Factory

    /** What they have encrypted is lost. */
    fun deleteKeys()
}

object AndroidEncryption : Encryption {
    private val keystore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    override fun key(key: KeystoreKey): SecretKey = keystore.getKey(key.name, null) as SecretKey? ?: make(key)

    private fun make(key: KeystoreKey): SecretKey {
        val spec = KeyGenParameterSpec.Builder(key.name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            // Not setUserAuthenticationRequired: Android deletes such a key together with the screen lock, and there is no backup.
            .setUnlockedDeviceRequired(key == KeystoreKey.MAIN)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    override fun databases(password: ByteArray): SupportSQLiteOpenHelper.Factory {
        System.loadLibrary("sqlcipher")
        return SupportOpenHelperFactory(password)
    }

    override fun deleteKeys() = KeystoreKey.entries.forEach { keystore.deleteEntry(it.name) }
}

/** A small file, encrypted with [key]. Every access throws [java.security.InvalidKeyException] while Android refuses the key. */
class KeystoreFile(file: File, private val key: KeystoreKey, private val encryption: Encryption) {
    private val file = AtomicFile(file)

    val exists: Boolean get() = file.baseFile.exists()

    fun read(): ByteArray {
        val content = file.readFully()
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.DECRYPT_MODE, encryption.key(key), GCMParameterSpec(TAG_BITS, content, 0, IV_BYTES))
        return cipher.doFinal(content, IV_BYTES, content.size - IV_BYTES)
    }

    /** It is on the disk when this returns. */
    fun write(content: ByteArray) {
        val cipher = Cipher.getInstance(AES_GCM)
        // The Keystore makes the IV itself, 12 bytes.
        cipher.init(Cipher.ENCRYPT_MODE, encryption.key(key))
        val encrypted = cipher.iv + cipher.doFinal(content)
        val stream = file.startWrite()
        stream.write(encrypted)
        file.finishWrite(stream)
    }

    private companion object {
        const val AES_GCM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** For the database [name], encrypted. Its random key lies beside it, encrypted with [key]. */
fun <T : RoomDatabase> encrypted(context: Context, type: Class<T>, name: String, key: KeystoreKey, encryption: Encryption): RoomDatabase.Builder<T> {
    val password = KeystoreFile(File(context.noBackupFilesDir, "$name.key"), key, encryption)
    if (!password.exists) {
        // A new key would not open it.
        check(!context.getDatabasePath(name).exists()) { "The key of $name is gone" }
        password.write(ByteArray(32).also(SecureRandom()::nextBytes))
    }
    // In this form SQLCipher takes the key as it is.
    val raw = "x'${password.read().toHexString()}'".toByteArray()
    return Room.databaseBuilder(context, type, name)
        .openHelperFactory(encryption.databases(raw))
        .addCallback(object : RoomDatabase.Callback() {
            // The default can lose the last changes when the power fails, and by then the backend has deleted its copy.
            override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA synchronous = FULL")
        })
}
