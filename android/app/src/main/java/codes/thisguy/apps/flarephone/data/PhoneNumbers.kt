package codes.thisguy.apps.flarephone.data

import android.telephony.PhoneNumberUtils
import java.util.Locale

/** Phone numbers between what people type, the wire format (docs/backend-api.yaml) and the screen. */
object PhoneNumbers {
    private val SHORT_CODE_LENGTH = 3..6

    /**
     * [input] as it goes on the wire, read in the country of the line, or null if it is not a
     * number. 3 to 6 digits without "+" are a short code and stay as they are. Service codes with
     * "*" or "#" are not numbers: without those characters they would dial someone else.
     */
    fun dialable(input: String, countryIso: String): String? {
        val number = withoutPostDial(input)
        if (number.any { it == '*' || it == '#' }) return null
        val digits = PhoneNumberUtils.normalizeNumber(number)
        val shortCode = digits.length in SHORT_CODE_LENGTH && number.none { it == '+' || it.isLetter() }
        return if (shortCode) digits else PhoneNumberUtils.formatNumberToE164(number, countryIso)
    }

    /** Drops everything after a pause or wait marker: digits to send once the call is up. */
    fun withoutPostDial(input: String): String = input.takeWhile { it != ',' && it != ';' }

    /** For display; unchanged if Android does not know the number. */
    fun format(number: String, countryIso: String = Locale.getDefault().country): String =
        PhoneNumberUtils.formatNumber(number, countryIso) ?: number
}
