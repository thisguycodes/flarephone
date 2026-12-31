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
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
@Config(qualifiers = "w400dp-h800dp-mdpi")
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
        // Half way, the top screen has moved away from the finger, with the dimmed dial pad behind it.
        val half = expected[2]
        assertEquals(listOf(GREEN, GREEN), listOf(half.center, half.right))
        assertTrue("$half", half.left.isDimmedRed())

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
            assertEquals(Pixels(color, color, color), pixels())
        }
    }

    @Test
    fun `a cancelled swipe leaves nothing behind`() {
        show()
        val expected = trace(listOf(KEYPAD, TOP), SETTLED) { swipe() }
        val seen = trace(listOf(KEYPAD, TOP), SETTLED) {
            swipe(complete = false)
            settle()
            assertEquals(Pixels(GREEN, GREEN, GREEN), pixels())
            swipe()
        }
        // The library is off by a frame here, which shows in the dimming.
        expected.zip(seen).forEach { (a, b) -> assertTrue("$expected / $seen", a.looksLike(b)) }
    }

    @Test
    fun `the screen shrinks away from the side of the swipe, also after a cancelled one`() {
        show()
        trace(listOf(KEYPAD, TOP), SETTLED) {
            swipe(complete = false)
            settle()
            val seen = swipe(edge = BackEventCompat.EDGE_RIGHT)
            val half = seen[2]
            assertEquals(listOf(GREEN, GREEN), listOf(half.left, half.center))
            assertTrue("$half", half.right.isDimmedRed())
            seen
        }
    }

    private fun Int.isDimmedRed() =
        android.graphics.Color.red(this) in 0x90..0xfe && this and 0xffff == 0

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

    private fun swipe(complete: Boolean = true, edge: Int = BackEventCompat.EDGE_LEFT): List<Pixels> {
        val dispatcher = rule.activity.onBackPressedDispatcher
        rule.runOnUiThread { dispatcher.dispatchOnBackStarted(event(0f, edge)) }
        val seen = listOf(0.1f, 0.3f, 0.5f, 0.8f).map { progress ->
            rule.runOnUiThread { dispatcher.dispatchOnBackProgressed(event(progress, edge)) }
            repeat(DRAWN_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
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

    private fun event(progress: Float, edge: Int) = BackEventCompat(100f * progress, 400f, progress, edge)

    private fun pixels(): Pixels = rule.runOnUiThread {
        val view = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        Pixels(bitmap.getPixel(6, 400), bitmap.getPixel(200, 400), bitmap.getPixel(393, 400))
    }

    private data class Pixels(val left: Int, val center: Int, val right: Int) {
        fun looksLike(other: Pixels) = listOf(left to other.left, center to other.center, right to other.right)
            .all { (a, b) -> abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)) <= 12 && a and 0xffff == b and 0xffff }

        override fun toString() = "%08x/%08x/%08x".format(left, center, right)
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
