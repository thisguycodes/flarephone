package codes.thisguy.apps.flarephone.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Fixed semantic colours of call controls; identical in both themes so they stay recognisable. */
object CallColors {
    val Answer = Color(0xFF1E8E3E)
    val HangUp = Color(0xFFD93025)
    val OnAction = Color(0xFFFFFFFF)
}

@Composable
fun FlarephoneTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, content = content)
}
