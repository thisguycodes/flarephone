package codes.thisguy.apps.flarephone

import android.app.KeyguardManager
import android.security.keystore.UserNotAuthenticatedException
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Keys in memory, and databases that are not encrypted. The files are, and the main key is refused while the phone is locked. */
object TestEncryption : Encryption {
    private val keys = ConcurrentHashMap<KeystoreKey, SecretKey>()

    /** Refuses the main key although Android says that the phone is unlocked. */
    var keystoreLocked = false

    override fun key(key: KeystoreKey): SecretKey {
        if (key == KeystoreKey.MAIN && (keystoreLocked || keyguard.isDeviceLocked)) throw UserNotAuthenticatedException()
        return keys.getOrPut(key) { SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES") }
    }

    override fun databases(password: ByteArray): SupportSQLiteOpenHelper.Factory {
        check(Regex("x'[0-9a-f]{64}'").matches(password.decodeToString()))
        return FrameworkSQLiteOpenHelperFactory()
    }

    override fun deleteKeys() = keys.clear()
}

private val keyguard get() = RuntimeEnvironment.getApplication().getSystemService(KeyguardManager::class.java)

fun setLocked(locked: Boolean) = shadowOf(keyguard).setIsDeviceLocked(locked)

/** The app itself, for a computer. */
class TestApplication : PhoneApplication() {
    override val encryption get() = TestEncryption
}
