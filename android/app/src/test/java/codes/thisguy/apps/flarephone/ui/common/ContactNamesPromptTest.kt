package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ContactNamesPromptTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @get:Rule(order = -10)
    val activity = object : ExternalResource() {
        override fun before() {
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `offers names and asks for the contacts only when told to`() {
        rule.setContent { ContactNamesPrompt() }
        rule.onNodeWithText("Show names from your contacts instead of numbers").assertIsDisplayed()
        rule.onNodeWithText("Allow").performClick()
        assertEquals(
            listOf(Manifest.permission.READ_CONTACTS),
            shadowOf(rule.activity).lastRequestedPermission.requestedPermissions.toList(),
        )
    }

    @Test
    fun `gone once allowed`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        rule.setContent { ContactNamesPrompt() }
        rule.onNodeWithText("Allow").assertDoesNotExist()
    }

    @Test
    fun `gone once refused`() {
        shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS, true)
        rule.setContent { ContactNamesPrompt() }
        rule.onNodeWithText("Allow").assertDoesNotExist()
    }
}
