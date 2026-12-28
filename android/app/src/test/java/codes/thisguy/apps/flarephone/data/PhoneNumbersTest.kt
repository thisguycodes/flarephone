package codes.thisguy.apps.flarephone.data

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneNumbersTest {
    @Test
    fun `national numbers are read in the country of the line`() {
        assertEquals("+12025550123", PhoneNumbers.dialable("(202) 555-0123", "US"))
        assertEquals("+442079460958", PhoneNumbers.dialable("020 7946 0958", "GB"))
        // Hungary and Russia have trunk prefixes other than 0.
        assertEquals("+3612345678", PhoneNumbers.dialable("06 1 234 5678", "HU"))
        assertEquals("+79123456789", PhoneNumbers.dialable("8 912 345-67-89", "RU"))
        // In Ivory Coast and Italy the leading zero belongs to the number.
        assertEquals("+2250707123456", PhoneNumbers.dialable("07 07 12 34 56", "CI"))
        assertEquals("+390612345678", PhoneNumbers.dialable("06 1234 5678", "IT"))
        assertEquals("+3612345678", PhoneNumbers.dialable("06 1 234 5678", "hu"))
    }

    @Test
    fun `international numbers do not depend on the line`() {
        assertEquals("+442079460958", PhoneNumbers.dialable(" +44 20 7946 0958 ", "US"))
        assertEquals("+442079460958", PhoneNumbers.dialable("011 44 20 7946 0958", "US"))
    }

    @Test
    fun `what is not a number in that country is refused`() {
        for (input in listOf("", "abc", "AMAZON", "555-0100", "020 7946 0958", "+15550000001", "12")) {
            assertNull(input, PhoneNumbers.dialable(input, "US"))
        }
        assertNull(PhoneNumbers.dialable("202 555 0123", ""))
    }

    @Test
    fun `short codes stay as they are in every country`() {
        for (country in listOf("US", "HU", "RU", "CI")) {
            assertEquals("72345", PhoneNumbers.dialable("723-45", country))
            assertEquals("911", PhoneNumbers.dialable("911", country))
            assertEquals("247365", PhoneNumbers.dialable("247365", country))
        }
        assertNull(PhoneNumbers.dialable("+72345", "US"))
    }

    @Test
    fun `service codes are not dialable, post-dial digits are dropped`() {
        assertNull(PhoneNumbers.dialable("*672025550123", "US"))
        assertNull(PhoneNumbers.dialable("*98", "US"))
        assertNull(PhoneNumbers.dialable("#31#2025550123", "US"))
        assertEquals("+12025550123", PhoneNumbers.dialable("2025550123,,1234#", "US"))
        assertEquals("+12025550123", PhoneNumbers.dialable("+12025550123;ext=9", "US"))
    }

    @Test
    fun `conversation key ignores order and duplicates`() {
        // The example in docs/backend-api.yaml.
        assertEquals(
            "line_1:+12025550123,+12025550142,24273",
            PhoneNumbers.conversationKey("line_1", listOf("+12025550142", "24273", "+12025550123", "24273")),
        )
        assertEquals("line_1:24273,AMAZON", PhoneNumbers.conversationKey("line_1", listOf("AMAZON", "24273")))
    }

    @Test
    fun `format leaves unknown numbers alone`() {
        assertEquals("+1 202-555-0100", PhoneNumbers.format("+12025550100", "US"))
        assertEquals("AMAZON", PhoneNumbers.format("AMAZON", "US"))
        assertEquals("", PhoneNumbers.format("", "US"))
    }
}
