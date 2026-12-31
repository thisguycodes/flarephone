package codes.thisguy.apps.flarephone.telecom

import android.Manifest
import android.content.Intent
import android.telecom.ConnectionService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TelecomCallTest {
    @Test
    fun `Telecom finds the service that lets the call screen open`() {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(ConnectionService.SERVICE_INTERFACE).setPackage(app.packageName)
        val service = app.packageManager.queryIntentServices(intent, 0).single().serviceInfo
        assertEquals(CallScreenPermit::class.java.name, service.name)
        assertTrue(service.exported)
        assertEquals(Manifest.permission.BIND_TELECOM_CONNECTION_SERVICE, service.permission)
    }
}
