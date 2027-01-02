package codes.thisguy.apps.flarephone.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SignOutViewModelTest {
    private var inCall = false
    private var signOuts = 0
    private val viewModel = SignOutViewModel({ signOuts++ }, { inCall })

    @Test
    fun `it asks first`() {
        viewModel.ask()
        assertEquals(SignOutStep.CONFIRM to 0, viewModel.step.value to signOuts)
        viewModel.confirm()
        assertEquals(SignOutStep.SIGNING_OUT to 1, viewModel.step.value to signOuts)
    }

    @Test
    fun `cancelled, or with a call, nobody is signed out`() {
        viewModel.ask()
        viewModel.cancel()
        assertNull(viewModel.step.value)

        viewModel.ask()
        inCall = true
        viewModel.confirm()
        assertNull(viewModel.step.value)
        assertEquals(0, signOuts)
    }
}
