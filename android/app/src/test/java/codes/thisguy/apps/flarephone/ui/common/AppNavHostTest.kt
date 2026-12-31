package codes.thisguy.apps.flarephone.ui.common

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import codes.thisguy.apps.flarephone.ui.navigateToTab
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Going back must look the same whatever happened before it, down to the pixel. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-mdpi")
class AppNavHostTest {
    @get:Rule(order = -10)
    val activity = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var nav: NavHostController

    @Test
    fun `back looks the same whichever tab came before and however soon it starts`() {
        show()
        val expected = trace(listOf(KEYPAD, OTHER, TOP), wait = SETTLED) { swipe() }
        // The top screen has shrunk in place, with the dial pad visible at the edge.
        assertEquals(Pixels(center = GREEN, edge = RED), expected[expected.lastIndex - 1])

        for (wait in listOf(0L, 16L, 50L, 200L, 650L, SETTLED)) {
            for (path in listOf(listOf(KEYPAD, TOP), listOf(KEYPAD, OTHER, TOP), listOf(KEYPAD, TOP, KEYPAD, TOP))) {
                assertEquals("$path after $wait ms", expected, trace(path, wait) { swipe() })
            }
        }
    }

    @Test
    fun `everything but a back swipe is immediate`() {
        show()
        val steps = listOf(
            GREEN to { nav.navigateToTab(TOP) },
            RED to { nav.navigateToTab(KEYPAD) },
            GREEN to { nav.navigateToTab(TOP) },
            RED to { rule.activity.onBackPressedDispatcher.onBackPressed() },
        )
        for ((color, step) in steps) {
            rule.runOnUiThread { step() }
            repeat(DRAWN_FRAMES) { rule.mainClock.advanceTimeByFrame() }
            assertEquals(Pixels(color, color), pixels())
        }
    }

    @Test
    fun `a cancelled swipe leaves nothing behind`() {
        show()
        val expected = trace(listOf(KEYPAD, TOP), SETTLED) { swipe() }
        val seen = trace(listOf(KEYPAD, TOP), SETTLED) {
            swipe(complete = false)
            settle()
            assertEquals(Pixels(GREEN, GREEN), pixels())
            swipe()
        }
        assertEquals(expected, seen)
    }

    private fun show() {
        rule.setContent {
            nav = rememberNavController()
            AppNavHost(nav, KEYPAD) {
                screen(KEYPAD) { Box(Modifier.fillMaxSize().background(Color.Red)) }
                screen(TOP) { Box(Modifier.fillMaxSize().background(Color.Green)) }
                screen(OTHER) { Box(Modifier.fillMaxSize().background(Color.Blue)) }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
    }

    /** Walks [path] with [wait] ms after each step, goes [back] and returns what was seen on the way. */
    private fun trace(path: List<String>, wait: Long, back: () -> List<Pixels>): List<Pixels> {
        path.forEach { route ->
            rule.runOnUiThread { nav.navigateToTab(route) }
            // The least a user's next touch is behind: the new screen has been drawn.
            repeat(DRAWN_FRAMES) { rule.mainClock.advanceTimeByFrame() }
            rule.mainClock.advanceTimeBy(wait)
        }
        val seen = back()
        settle()
        assertEquals(KEYPAD, nav.currentDestination?.route)
        return seen + pixels()
    }

    private fun swipe(complete: Boolean = true): List<Pixels> {
        val dispatcher = rule.activity.onBackPressedDispatcher
        rule.runOnUiThread { dispatcher.dispatchOnBackStarted(event(0f)) }
        val seen = listOf(0.1f, 0.3f, 0.5f, 0.9f).map { progress ->
            rule.runOnUiThread { dispatcher.dispatchOnBackProgressed(event(progress)) }
            repeat(DRAWN_FRAMES) { rule.mainClock.advanceTimeByFrame() }
            pixels()
        }
        rule.runOnUiThread { if (complete) dispatcher.onBackPressed() else dispatcher.dispatchOnBackCancelled() }
        return seen
    }

    /** In steps: a cancelled swipe is animated back by coroutines that need the looper in between. */
    private fun settle() = repeat(20) {
        rule.mainClock.advanceTimeBy(SETTLED / 20)
        rule.waitForIdle()
    }

    private fun event(progress: Float) = BackEventCompat(100f * progress, 400f, progress, BackEventCompat.EDGE_LEFT)

    private fun pixels(): Pixels = rule.runOnUiThread {
        val view = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        Pixels(center = bitmap.getPixel(200, 400), edge = bitmap.getPixel(6, 400))
    }

    private data class Pixels(val center: Int, val edge: Int) {
        override fun toString() = "%08x/%08x".format(center, edge)
    }

    private companion object {
        const val KEYPAD = "keypad"
        const val TOP = "top"
        const val OTHER = "other"
        const val RED = 0xffff0000.toInt()
        const val GREEN = 0xff00ff00.toInt()
        const val SETTLED = 2_000L
        const val DRAWN_FRAMES = 6
    }
}
