package codes.thisguy.apps.flarephone.ui.common

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigationevent.NavigationEvent

/**
 * The app's only NavHost. Only a back swipe animates, and always the same way: the screen shrinks away
 * from the finger, over the one behind it. Every other change of screen, tabs included, is immediate.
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
    NavHost(
        navController = navController,
        startDestination = startDestination,
        modifier = modifier,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None },
        // Not the default fade: the screen behind is simply there.
        predictivePopEnterTransition = { EnterTransition.None },
        predictivePopExitTransition = { swipeEdge ->
            val towards = when (swipeEdge) {
                NavigationEvent.EDGE_LEFT -> 1f
                NavigationEvent.EDGE_RIGHT -> 0f
                else -> 0.5f
            }
            scaleOut(targetScale = 0.7f, transformOrigin = TransformOrigin(towards, 0.5f))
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
    ) = graph.composable(route, arguments) { content(it) }
}
