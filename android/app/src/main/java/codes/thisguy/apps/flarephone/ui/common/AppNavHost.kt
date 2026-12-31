package codes.thisguy.apps.flarephone.ui.common

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.unveilIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigationevent.NavigationEvent

/**
 * The app's only NavHost. Only a back swipe animates, and always the same way: the screen shrinks a
 * little and moves away from the finger, over the dimmed one behind it. Every other change of screen, tabs included, is immediate.
 *
 * That is what keeps the swipe consistent. A swipe that starts while another animation is running
 * does not play its own; it continues the running one from where it was. With no other animations
 * there is nothing to continue. So neither this host nor its screens can be given transitions.
 */
@Composable
fun AppNavHost(
    navController: NavHostController,
    startDestination: String,
    modifier: Modifier = Modifier,
    screens: Screens.() -> Unit,
) {
    val scrim = MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)
    NavHost(
        navController = navController,
        startDestination = startDestination,
        modifier = modifier,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None },
        // Shorter than the slide: as long as it, the library plays the first swipe on a screen ahead of later ones.
        predictivePopEnterTransition = { unveilIn(tween(200), scrim) },
        predictivePopExitTransition = { swipeEdge ->
            val away = if (swipeEdge == NavigationEvent.EDGE_RIGHT) -1 else 1
            scaleOut(tween(BACK_MS, easing = LinearOutSlowInEasing), targetScale = 0.9f) +
                slideOutHorizontally(tween(BACK_MS, easing = nudgeThenLeave)) { width -> away * width }
        },
        builder = { Screens(this).screens() },
    )
}

/** The graph of an [AppNavHost]. */
class Screens(private val graph: NavGraphBuilder) {
    fun screen(
        route: String,
        arguments: List<NamedNavArgument> = emptyList(),
        content: @Composable (NavBackStackEntry) -> Unit,
    ) = graph.composable(route, arguments) {
        // Always, so that there is nothing to animate: at rest the corners show the same colour behind.
        Box(Modifier.clip(MaterialTheme.shapes.extraLarge).background(MaterialTheme.colorScheme.background)) { content(it) }
    }
}

private const val BACK_MS = 300

/** Fills the gap the shrinking leaves on the far side (5 % of the width), then leaves the screen. */
private val nudgeThenLeave = Easing { 0.05f * LinearOutSlowInEasing.transform(it) + 0.95f * EaseInExpo.transform(it) }
