package codes.thisguy.apps.flarephone.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushTest {
    @Test
    fun `entries, with and without their payload`() {
        val numbers = mapOf("deviceId" to "d1", "number" to "7", "previous" to "5", "future" to "1")
        assertEquals(Push("d1", QueueEntry(7, 5)), Push.parse(numbers))
        assertEquals(
            Push("d1", QueueEntry(7, 5, "k1", "c2VhbGVk")), Push.parse(numbers + mapOf("keyId" to "k1", "entry" to "c2VhbGVk")),
        )
        assertEquals(
            Push("d1", QueueEntry(7, 5, "k1", "c2VhbGVk", "k2", "dGV4dA==")),
            Push.parse(numbers + mapOf("keyId" to "k1", "entry" to "c2VhbGVk", "contentKeyId" to "k2", "content" to "dGV4dA==")),
        )
    }

    @Test
    fun `anything else is not ours`() {
        assertNull(Push.parse(emptyMap()))
        assertNull(Push.parse(mapOf("number" to "7", "previous" to "5")))
        assertNull(Push.parse(mapOf("deviceId" to "d1", "number" to "seven", "previous" to "5")))
        assertNull(Push.parse(mapOf("deviceId" to "d1", "number" to "7")))
        assertNull(Push.parse(mapOf("deviceId" to "d1", "keyId" to "k1", "call" to "c2VhbGVk")))
    }
}
