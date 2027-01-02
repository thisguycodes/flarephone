package codes.thisguy.apps.flarephone.backend

import android.content.Context
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.Attachment
import codes.thisguy.apps.flarephone.data.CallEnd
import codes.thisguy.apps.flarephone.data.CallStart
import codes.thisguy.apps.flarephone.data.Conversation
import codes.thisguy.apps.flarephone.data.MessageRecord
import codes.thisguy.apps.flarephone.data.encryptTo
import codes.thisguy.apps.flarephone.data.mediaFile
import java.util.Base64
import java.util.UUID

/** The history of the mock account. All of it is read. */
object SeedHistory {
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE

    // 1x1 PNG.
    private const val PNG_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

    private class Text(val inbound: Boolean, val agoMs: Long, val text: String, val photo: Boolean = false)

    /** Once: not after another sign-in. */
    suspend fun addTo(context: Context, db: AppDatabase) {
        if (db.messageDao().all().isNotEmpty()) return
        addCalls(db)
        for (message in messages()) {
            val photos = message.attachments.mapIndexed { position, photo ->
                photo.copy(key = Base64.getDecoder().decode(PNG_BASE64).inputStream().encryptTo(context.mediaFile(message.id, position)))
            }
            db.messageDao().upsert(message.copy(attachments = photos))
        }
    }

    private suspend fun addCalls(db: AppDatabase) {
        val (personal, work) = FakeBackendApi.LINES
        suspend fun add(direction: CallDirection, line: Line, remote: String, agoMs: Long, talkMs: Long?, reason: CallEndReason) {
            val id = UUID.randomUUID().toString()
            val started = System.currentTimeMillis() - agoMs
            db.callDao().insertStart(CallStart(id, telecomId = null, line.id, direction, remote, started))
            db.callDao().insertEnd(CallEnd(id, talkMs?.let { started + 6_000 }, started + 6_000 + (talkMs ?: 20_000), reason))
        }
        add(CallDirection.INBOUND, personal, "+12025550123", 2 * HOUR, 5 * MINUTE, CallEndReason.REMOTE_HANGUP)
        add(CallDirection.OUTBOUND, personal, "+12025550142", 5 * HOUR, 90_000, CallEndReason.LOCAL_HANGUP)
        add(CallDirection.INBOUND, personal, "+12025550167", 26 * HOUR, null, CallEndReason.TIMEOUT)
        add(CallDirection.OUTBOUND, work, "+12025550188", 30 * HOUR, null, CallEndReason.BUSY)
        add(CallDirection.INBOUND, work, "+12025550188", 49 * HOUR, 12 * MINUTE, CallEndReason.LOCAL_HANGUP)
    }

    /** What only [OtherPhone] has. */
    fun otherPhone() = conversation(
        FakeBackendApi.LINES.first(), "+12025550155",
        Text(true, 72 * HOUR, "Only your other phone has this."),
        Text(false, 71 * HOUR, "Not any more."),
    )

    private fun messages(): List<MessageRecord> {
        val (personal, work) = FakeBackendApi.LINES
        return conversation(
            personal, "+12025550123",
            Text(true, 3 * HOUR, "Are we still on for lunch tomorrow?"),
            Text(false, 3 * HOUR - MINUTE, "Yes! 12:30 at the usual place?"),
            Text(true, 2 * HOUR + 10 * MINUTE, "Perfect. I'll call you when I'm outside."),
            Text(true, 40 * MINUTE, "Running five minutes late, sorry!"),
        ) + conversation(
            personal, "+12025550142",
            Text(false, 27 * HOUR, "How was the trip?"),
            Text(true, 26 * HOUR, "Look at this view", photo = true),
            Text(false, 26 * HOUR - 2 * MINUTE, "Wow. Jealous."),
        ) + conversation(
            work, "+12025550188",
            Text(true, 50 * HOUR, "Can you send over the Q4 numbers?"),
            Text(false, 49 * HOUR, "Sent. Let me know if anything looks off."),
        )
    }

    private fun conversation(line: Line, remote: String, vararg texts: Text) = texts.map {
        MessageRecord(
            id = UUID.randomUUID().toString(),
            conversationId = Conversation.of(line.id, listOf(remote)).id,
            direction = if (it.inbound) MessageDirection.INBOUND else MessageDirection.OUTBOUND,
            from = if (it.inbound) remote else line.number,
            text = it.text,
            attachments = if (it.photo) listOf(Attachment("image/png", "sunset.png")) else emptyList(),
            status = if (it.inbound) MessageStatus.RECEIVED else MessageStatus.DELIVERED,
            sentAt = System.currentTimeMillis() - it.agoMs,
            attempt = 1,
        )
    }
}
