package codes.thisguy.apps.flarephone.backend

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrefsTokenStoreTest {
    private fun store() = PrefsTokenStore(RuntimeEnvironment.getApplication())

    @Test
    fun `starts empty, saves, survives a restart and clears`() {
        val store = store()
        assertNull(store.token.value)

        store.save("t1")
        assertEquals("t1", store.token.value)

        val restarted = store()
        assertEquals("t1", restarted.token.value)

        restarted.clear()
        assertNull(restarted.token.value)
        assertNull(store().token.value)
    }
}
