package codes.thisguy.apps.flarephone

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.PeopleContract
import android.provider.PeopleContract.Persons
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.data.Account
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.ui.IntentDestination
import codes.thisguy.apps.flarephone.ui.IntentRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PeopleDirectoryTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val line = Line("l1", "+442079460000", "GB", "Work")
    private val persons = Uri.parse("content://${app.packageName}.people/persons")

    /** As Persons.Query.Builder makes it, which the Android of these tests does not have. */
    private fun args(vararg queries: Pair<String, List<String>>) = Bundle().apply {
        putParcelableArrayList(
            PeopleContract.QUERY_ARG_QUERIES,
            queries.mapTo(ArrayList()) { (type, values) ->
                Bundle().apply {
                    putString(PeopleContract.QUERY_ARG_SELECTION_TYPE, type)
                    putStringArray(PeopleContract.QUERY_ARG_SELECTION_VALUE, values.toTypedArray())
                }
            },
        )
    }

    private fun Cursor.rows(vararg columns: String) =
        generateSequence { if (moveToNext()) columns.map { getString(getColumnIndexOrThrow(it)) } else null }.toList()

    @Test
    fun `a number that can be called and texted is a person`() {
        val cursor = people(persons, args(Persons.Query.SELECTION_TYPE_PHONE to listOf("+442079460018")), line)
        val voiceAndText = PeopleContract.Capability.VOICE_REACHABILITY or PeopleContract.Capability.TEXT_REACHABILITY
        assertEquals(
            listOf(listOf("+442079460018", "+44 20 7946 0018", null, "$voiceAndText", "0", "selection-type-phone", "+442079460018")),
            cursor.rows(
                Persons.LOOKUP_KEY, Persons.DISPLAY_NAME, Persons.PHOTO_URI, Persons.CAPABILITY, Persons.IS_KNOWN,
                PeopleContract.QUERY_ARG_SELECTION_TYPE, PeopleContract.QUERY_ARG_SELECTION_VALUE,
            ),
        )
    }

    @Test
    fun `every answer repeats what was asked, whatever the spelling`() {
        val cursor = people(
            persons,
            args(
                Persons.Query.SELECTION_TYPE_PHONE to listOf("020 7946 0018", "+12025550142"),
                Persons.Query.SELECTION_TYPE_LOOKUP_KEY to listOf("+442079460018"),
            ),
            line,
        )
        assertEquals(
            listOf(
                listOf("+442079460018", "selection-type-phone", "020 7946 0018"),
                listOf("+12025550142", "selection-type-phone", "+12025550142"),
                listOf("+442079460018", "selection-type-lookup-key", "+442079460018"),
            ),
            cursor.rows(Persons.LOOKUP_KEY, PeopleContract.QUERY_ARG_SELECTION_TYPE, PeopleContract.QUERY_ARG_SELECTION_VALUE),
        )
    }

    @Test
    fun `short codes, service codes, nonsense and the line itself are nobody`() {
        val numbers = listOf("72345", "*67#", "0", "", line.number)
        assertEquals(0, people(persons, args(Persons.Query.SELECTION_TYPE_PHONE to numbers), line).count)
    }

    @Test
    fun `e-mail, groups and no question at all give an empty answer with its columns`() {
        val others = args(
            Persons.Query.SELECTION_TYPE_EMAIL to listOf("thisguy@example.com"),
            Persons.Query.SELECTION_TYPE_GROUP_LOOKUP_KEY to listOf("+442079460018"),
        )
        for (queryArgs in listOf(others, Bundle(), null)) {
            val cursor = people(persons, queryArgs, line)
            assertEquals(0, cursor.count)
            assertTrue(Persons.LOOKUP_KEY in cursor.columnNames)
        }
        val groups = people(
            Uri.parse("content://${app.packageName}.people/groups"),
            args(PeopleContract.Groups.Query.SELECTION_TYPE_LOOKUP_KEY to listOf("+442079460018")),
            line,
        )
        assertEquals(0, groups.count)
        assertEquals(
            listOf(
                PeopleContract.Groups.LOOKUP_KEY, PeopleContract.Groups.DISPLAY_NAME,
                PeopleContract.QUERY_ARG_SELECTION_TYPE, PeopleContract.QUERY_ARG_SELECTION_VALUE,
            ),
            groups.columnNames.toList(),
        )
    }

    @Test
    fun `without a line there is nobody`() {
        assertEquals(0, people(persons, args(Persons.Query.SELECTION_TYPE_PHONE to listOf("+442079460018")), null).count)
    }

    @Test
    fun `Android is to ask again when the number or the country changes, not at the start`() = runBlocking {
        val loggedIn = SessionState.LoggedIn(Account("thisguy@example.com", "ThisGuy"), emptyList(), null, signInAgain = false)
        val states = MutableStateFlow<SessionState>(SessionState.LoggedOut)
        var changes = 0
        val work = launch(Dispatchers.Unconfined) { peopleChanges(states).collect { changes++ } }
        val american = Line("l2", "+12025550142", "US", "Personal")
        for ((state, expected) in listOf(
            loggedIn to 0,
            // Comes with the first sync, or days later.
            loggedIn.copy(lines = listOf(line, american)) to 1,
            loggedIn.copy(lines = listOf(line.copy(label = "Office"), american), signInAgain = true) to 1,
            loggedIn.copy(lines = listOf(line, american), selectedLineId = "l2") to 2,
            SessionState.LoggedOut to 3,
        )) {
            states.value = state
            assertEquals("$state", expected, changes)
        }
        work.cancel()
    }

    @Test
    fun `no other app can ask or start a call directly`() {
        val provider = app.packageManager.resolveContentProvider("${app.packageName}.people", 0)!!
        assertTrue(provider.exported)
        assertEquals(BIND_DIRECTORY_SEARCH, provider.readPermission)

        val entries = app.packageManager.queryIntentActivities(
            Intent(PeopleContract.Intents.ACTION_START_PEOPLE_INTERACTION).setPackage(app.packageName), PackageManager.MATCH_DEFAULT_ONLY,
        )
        val entry = entries.single().activityInfo
        assertEquals(AppIntents.PEOPLE_INTERACTION, entry.name)
        assertEquals(AppIntents.MAIN_ACTIVITY, entry.targetActivity)
        assertTrue(entry.exported)
        assertEquals(BIND_DIRECTORY_SEARCH, entry.permission)
    }

    private fun interaction(
        type: String,
        activity: String = AppIntents.PEOPLE_INTERACTION,
        selection: String = Persons.Query.SELECTION_TYPE_PHONE,
    ) =
        Intent(PeopleContract.Intents.ACTION_START_PEOPLE_INTERACTION)
            .setClassName(app, activity)
            .putExtra(PeopleContract.Intents.EXTRA_PEOPLE_INTERACTION_TYPE, type)
            .putExtra(PeopleContract.Intents.EXTRA_PEOPLE_QUERY_ARGS, args(selection to listOf("+442079460018")))

    @Test
    fun `a contact card calls and texts`() {
        for (selection in listOf(Persons.Query.SELECTION_TYPE_PHONE, Persons.Query.SELECTION_TYPE_LOOKUP_KEY)) {
            assertEquals(IntentDestination.Call("+442079460018"), IntentRouter.parse(interaction(VOICE, selection = selection)))
            assertEquals(
                IntentDestination.Compose(listOf("+442079460018"), null),
                IntentRouter.parse(interaction(PeopleContract.Intents.PEOPLE_INTERACTION_TYPE_MESSAGE, selection = selection)),
            )
        }
        assertNull(IntentRouter.parse(interaction(PeopleContract.Intents.PEOPLE_INTERACTION_TYPE_VIDEO)))
        assertNull(IntentRouter.parse(interaction(VOICE, selection = Persons.Query.SELECTION_TYPE_EMAIL)))
        assertNull(IntentRouter.parse(Intent().setClassName(app, AppIntents.PEOPLE_INTERACTION)))
    }

    @Test
    fun `the same intent sent to the main activity does nothing`() {
        assertNull(IntentRouter.parse(interaction(VOICE, activity = AppIntents.MAIN_ACTIVITY)))
    }

    @Test
    fun `opening the app again from the recent apps does not call again`() {
        assertNull(IntentRouter.parse(interaction(VOICE).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
    }

    private companion object {
        const val BIND_DIRECTORY_SEARCH = "android.permission.BIND_DIRECTORY_SEARCH"
        const val VOICE = PeopleContract.Intents.PEOPLE_INTERACTION_TYPE_VOICE
    }
}
