package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.PhoneLookup
import codes.thisguy.apps.flarephone.data.SystemContactNames
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ContactNamesTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    /** Answers phone lookups from [contacts] and counts them. */
    private class Lookups : ContentProvider() {
        val contacts = mutableMapOf<String, String>()
        var count = 0
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor {
            count++
            return MatrixCursor(arrayOf(PhoneLookup.DISPLAY_NAME)).apply { contacts[uri.lastPathSegment]?.let { addRow(arrayOf(it)) } }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private val lookups = Lookups()

    @Before
    fun register() = ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, lookups)

    @Test
    fun `a name is looked up once until refresh`() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        lookups.contacts["+12025550123"] = "Ada"
        val names = SystemContactNames(app)
        assertEquals("Ada", names.nameFor("+12025550123"))
        assertNull(names.nameFor("+12025550142"))
        lookups.contacts["+12025550142"] = "Grace"
        assertEquals("Ada", names.nameFor("+12025550123"))
        assertNull(names.nameFor("+12025550142"))
        assertEquals(2, lookups.count)

        names.refresh()
        assertEquals(1, names.version.value)
        assertEquals("Grace", names.nameFor("+12025550142"))
    }

    @Test
    fun `without permission or number there is no name and no query`() = runTest {
        lookups.contacts["+12025550123"] = "Ada"
        val names = SystemContactNames(app)
        assertNull(names.nameFor("+12025550123"))
        assertNull(names.nameFor(""))
        assertEquals(0, lookups.count)
    }
}
