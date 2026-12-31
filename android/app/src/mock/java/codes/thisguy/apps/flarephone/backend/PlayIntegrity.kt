package codes.thisguy.apps.flarephone.backend

import android.content.Context

/** mock flavor: its backend never asks. */
@Suppress("UNUSED_PARAMETER")
object PlayIntegrity {
    fun prepare(context: Context) = Unit

    fun token(context: Context, challenge: String): String = error("the mock backend has no challenge")
}
