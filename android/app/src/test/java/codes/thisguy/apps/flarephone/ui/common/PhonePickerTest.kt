package codes.thisguy.apps.flarephone.ui.common

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhonePickerTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()

    /** The host activity is not in the app's manifest. */
    private val host = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(host).around(compose)

    /** The contacts provider with one phone number. */
    private class OnePhone(private val number: String) : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor =
            MatrixCursor(arrayOf(Phone.NUMBER)).apply { addRow(arrayOf(number)) }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private var picked: String? = null

    private fun pick(resultCode: Int, row: Uri?) {
        compose.setContent {
            val pick = rememberPhonePicker { picked = it }
            Button(onClick = pick) { Text("pick") }
        }
        compose.onNodeWithText("pick").performClick()
        val request = shadowOf(compose.activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_PICK, request.action)
        assertEquals(Phone.CONTENT_TYPE, request.type)
        compose.runOnUiThread {
            shadowOf(compose.activity).receiveResult(request, resultCode, Intent().setData(row))
        }
    }

    @Test
    fun `the picked number arrives as digits, without its post-dial part`() {
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, OnePhone("1-800-FLOWERS,,12"))
        pick(Activity.RESULT_OK, Uri.withAppendedPath(Phone.CONTENT_URI, "1"))
        compose.waitUntil { picked != null }
        assertEquals("1-800-3569377", picked)
    }

    @Test
    fun `nothing happens when the picker is left without a choice`() {
        pick(Activity.RESULT_CANCELED, null)
        compose.waitForIdle()
        assertNull(picked)
    }
}
