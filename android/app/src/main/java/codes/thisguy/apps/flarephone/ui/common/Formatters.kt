package codes.thisguy.apps.flarephone.ui.common

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.PhoneNumbers

/** Who a call is with: the name, else the number, else "Unknown caller" (withheld caller ID). */
@Composable
fun callerName(displayName: String?, number: String): String =
    displayName?.takeIf { it.isNotBlank() }
        ?: PhoneNumbers.format(number).ifBlank { stringResource(R.string.unknown_caller) }

/** [numbers] in order, each with its contact name or else the formatted number. */
suspend fun ContactNames.labels(numbers: List<String>): Map<String, String> =
    numbers.associateWith { nameFor(it) ?: PhoneNumbers.format(it) }

object Formatters {
    /** mm:ss, or h:mm:ss from one hour on. */
    fun duration(millis: Long): String = DateUtils.formatElapsedTime(millis.coerceAtLeast(0) / 1000)

    fun relativeTime(context: Context, epochMs: Long, now: Long = System.currentTimeMillis()): String =
        when {
            DateUtils.isToday(epochMs) -> DateUtils.formatDateTime(context, epochMs, DateUtils.FORMAT_SHOW_TIME)
            now - epochMs < 6 * DateUtils.DAY_IN_MILLIS ->
                DateUtils.formatDateTime(context, epochMs, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY or DateUtils.FORMAT_SHOW_TIME)
            else -> DateUtils.formatDateTime(context, epochMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
        }
}
