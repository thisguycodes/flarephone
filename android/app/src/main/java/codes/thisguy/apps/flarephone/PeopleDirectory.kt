package codes.thisguy.apps.flarephone

import android.annotation.SuppressLint
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.PeopleContract
import android.provider.PeopleContract.Persons
import android.util.Log
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.SessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

/**
 * Tells Android which numbers of the user's contacts Flarephone can call and text, so that a contact card can offer it.
 * Android asks with the numbers; the app does not read the contacts for this.
 */
class PeopleDirectory : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, queryArgs: Bundle?, cancellationSignal: CancellationSignal?): Cursor {
        // The question may have started the app, and come before the container is there. The main thread makes it first.
        val session = runBlocking(Dispatchers.Main.immediate) { context!!.appContainer.session.state.value }
        return people(uri, queryArgs, (session as? SessionState.LoggedIn)?.line)
    }

    /** Android calls the one with the [Bundle]. */
    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}

/** A [number] as it was asked for, by [type]. */
data class NumberQuery(val type: String, val number: String)

/** The numbers in the arguments of a query. The lookup key of a person is the number, too; e-mail and groups are left out. */
@SuppressLint("InlinedApi")
fun Bundle.numberQueries(): List<NumberQuery> =
    getParcelableArrayList(PeopleContract.QUERY_ARG_QUERIES, Bundle::class.java).orEmpty().flatMap { query ->
        val type = query.getString(PeopleContract.QUERY_ARG_SELECTION_TYPE)
        if (type != Persons.Query.SELECTION_TYPE_PHONE && type != Persons.Query.SELECTION_TYPE_LOOKUP_KEY) return@flatMap emptyList()
        query.getStringArray(PeopleContract.QUERY_ARG_SELECTION_VALUE).orEmpty().map { NumberQuery(type, it) }
    }

/** One row for each number that can be called and texted from [line]; none while there is no line, or nobody is signed in. */
@SuppressLint("InlinedApi")
internal fun people(uri: Uri, queryArgs: Bundle?, line: Line?): Cursor {
    if (uri.lastPathSegment == "groups") return MatrixCursor(GROUP_COLUMNS)
    val cursor = MatrixCursor(PERSON_COLUMNS)
    if (line == null) return cursor
    for (query in queryArgs?.numberQueries().orEmpty()) {
        // Short codes, which have no "+", cannot be called.
        val number = PhoneNumbers.dialable(query.number, line.countryIso)?.takeIf { it.startsWith('+') && it != line.number } ?: continue
        cursor.newRow()
            .add(Persons.LOOKUP_KEY, number)
            // The app has no name of its own for anybody, and so knows nobody.
            .add(Persons.DISPLAY_NAME, PhoneNumbers.format(number, line.countryIso))
            .add(Persons.IS_KNOWN, 0)
            .add(Persons.CAPABILITY, PeopleContract.Capability.VOICE_REACHABILITY or PeopleContract.Capability.TEXT_REACHABILITY)
            .add(PeopleContract.QUERY_ARG_SELECTION_TYPE, query.type)
            .add(PeopleContract.QUERY_ARG_SELECTION_VALUE, query.number)
    }
    return cursor
}

/** One value each time the answers of [people] change, which depend on the line. A start of the app changes nothing. */
internal fun peopleChanges(session: Flow<SessionState>): Flow<Unit> =
    session.map { state -> (state as? SessionState.LoggedIn)?.line?.let { it.number to it.countryIso } }.distinctUntilChanged().drop(1).map {}

/** Android keeps the answers, so it has to ask again when they all change. Without the People Directory there is nothing to do. */
fun refreshPeopleDirectory(context: Context) {
    if (Build.VERSION.SDK_INT_FULL < Build.VERSION_CODES_FULL.CINNAMON_BUN_2) return
    Log.i("PeopleDirectory", "refresh accepted: ${PeopleContract.Directory.requestRefresh(context, null)}")
}

@SuppressLint("InlinedApi")
private val PERSON_COLUMNS = arrayOf(
    Persons.LOOKUP_KEY, Persons.DISPLAY_NAME, Persons.PHOTO_URI, Persons.CAPABILITY, Persons.IS_KNOWN,
    PeopleContract.QUERY_ARG_SELECTION_TYPE, PeopleContract.QUERY_ARG_SELECTION_VALUE,
)

@SuppressLint("InlinedApi")
private val GROUP_COLUMNS = arrayOf(
    PeopleContract.Groups.LOOKUP_KEY, PeopleContract.Groups.DISPLAY_NAME,
    PeopleContract.QUERY_ARG_SELECTION_TYPE, PeopleContract.QUERY_ARG_SELECTION_VALUE,
)
