package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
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
        rule.onNodeWithText("Show contact names").performClick()
        assertEquals(
            listOf(Manifest.permission.READ_CONTACTS),
            shadowOf(rule.activity).lastRequestedPermission.requestedPermissions.toList(),
        )
    }

    @Test
    fun `gone once allowed`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        rule.setContent { ContactNamesPrompt() }
        rule.onNodeWithText("Show contact names").assertDoesNotExist()
    }

    @Test
    fun `stays after a refusal`() {
        rule.setContent { ContactNamesPrompt() }
        tapAndRefuse(rationaleAfter = true)
        rule.onNodeWithText("Open settings").assertDoesNotExist()
        rule.onNodeWithText("Show contact names").assertExists()
    }

    @Test
    fun `offers the settings once Android no longer asks`() {
        rule.setContent { ContactNamesPrompt() }
        tapAndRefuse(rationaleAfter = false)
        generateSequence { shadowOf(rule.activity).nextStartedActivity }.count() // Android's own prompt
        rule.onNodeWithText("Open settings").performClick()
        assertEquals(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            shadowOf(rule.activity).nextStartedActivity.action,
        )
        rule.onNodeWithText("Show contact names").assertExists()
    }

    @Test
    fun `the settings offer goes away when the screen is left`() {
        rule.setContent { ContactNamesPrompt() }
        tapAndRefuse(rationaleAfter = false)
        rule.onNodeWithText("Open settings").assertExists()
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.onNodeWithText("Open settings").assertDoesNotExist()
        rule.onNodeWithText("Show contact names").assertExists()
    }

    @Test
    fun `gone when allowed in the settings`() {
        rule.setContent { ContactNamesPrompt() }
        rule.onNodeWithText("Show contact names").assertExists()
        rule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.onNodeWithText("Show contact names").assertDoesNotExist()
    }

    private fun tapAndRefuse(rationaleAfter: Boolean) {
        rule.onNodeWithText("Show contact names").performClick()
        val asked = shadowOf(rule.activity).lastRequestedPermission
        shadowOf(app.packageManager)
            .setShouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS, rationaleAfter)
        rule.runOnUiThread {
            rule.activity.onRequestPermissionsResult(
                asked.requestCode,
                asked.requestedPermissions,
                intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }
        rule.waitForIdle()
    }
}
