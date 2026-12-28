package codes.thisguy.apps.flarephone.ui

import android.telephony.TelephonyManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTelephonyManager

@Implements(TelephonyManager::class)
class EmergencyNumberShadow : ShadowTelephonyManager() {
    @Implementation
    override fun isEmergencyNumber(number: String): Boolean = number in numbers

    companion object {
        var numbers = emptySet<String>()
    }
}
