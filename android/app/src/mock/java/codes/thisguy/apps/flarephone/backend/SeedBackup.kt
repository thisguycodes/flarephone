package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.data.BackedUpMessage
import codes.thisguy.apps.flarephone.data.BackedUpMonth
import codes.thisguy.apps.flarephone.data.BackupCipher
import codes.thisguy.apps.flarephone.data.CallInfo
import codes.thisguy.apps.flarephone.data.PasskeyFile
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/** The history of the mock account, as an earlier phone of the user has left it in the backup. All of it is read. */
object SeedBackup {
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE

    // 1x1 PNG.
    private const val PNG_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

    private class Text(val inbound: Boolean, val agoMs: Long, val text: String, val photo: Boolean = false)

    suspend fun write(drive: DriveFiles) {
        val key = ByteArray(BackupCipher.KEY_BYTES).also(SecureRandom()::nextBytes)
        val cipher = BackupCipher(key)
        val passkeyFile = PasskeyFile.name(cipher.id, passkeyId = "seed")
        drive.write(null, passkeyFile, mac = "", BackupCipher(FakePasskeys.SECRET).seal(passkeyFile, key))
        val device = UUID.randomUUID().toString()
        suspend fun put(name: String, content: ByteArray) = drive.write(null, name, cipher.mac(name, content), cipher.seal(name, content))

        val messages = messages()
        put(cipher.keysName(device), BackendJson.encodeToString(listOf(SealingKey.generate())).toByteArray())
        BackedUpMonth.split(messages.map { BackedUpMessage(it, read = true) }, calls()).forEach { (month, content) ->
            put(cipher.monthName(device, month), BackendJson.encodeToString(content).toByteArray())
        }
        messages.filter { it.media.isNotEmpty() }.forEach { put(cipher.pictureName(it.id, 0), Base64.getDecoder().decode(PNG_BASE64)) }
    }

    private fun calls(): List<CallInfo> {
        val (personal, work) = FakeBackendApi.LINES
        return listOf(
            call(CallDirection.INBOUND, personal, "+12025550123", 2 * HOUR, 5 * MINUTE, CallEndReason.REMOTE_HANGUP),
            call(CallDirection.OUTBOUND, personal, "+12025550142", 5 * HOUR, 90_000, CallEndReason.LOCAL_HANGUP),
            call(CallDirection.INBOUND, personal, "+12025550167", 26 * HOUR, null, CallEndReason.TIMEOUT),
            call(CallDirection.OUTBOUND, work, "+12025550188", 30 * HOUR, null, CallEndReason.BUSY),
            call(CallDirection.INBOUND, work, "+12025550188", 49 * HOUR, 12 * MINUTE, CallEndReason.LOCAL_HANGUP),
        )
    }

    private fun call(direction: CallDirection, line: Line, remote: String, agoMs: Long, talkMs: Long?, reason: CallEndReason): CallInfo {
        val started = System.currentTimeMillis() - agoMs
        val inbound = direction == CallDirection.INBOUND
        return CallInfo(
            callId = UUID.randomUUID().toString(),
            direction = direction,
            lineId = line.id,
            from = if (inbound) remote else line.number,
            to = if (inbound) line.number else remote,
            endReason = reason,
            startedAt = started,
            answeredAt = talkMs?.let { started + 6_000 },
            endedAt = started + 6_000 + (talkMs ?: 20_000),
        )
    }

    private fun messages(): List<Message> {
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
        Message(
            id = UUID.randomUUID().toString(),
            lineId = line.id,
            direction = if (it.inbound) MessageDirection.INBOUND else MessageDirection.OUTBOUND,
            from = if (it.inbound) remote else line.number,
            participants = listOf(remote),
            text = it.text,
            media = if (it.photo) listOf(MediaRef("image/png", "sunset.png")) else emptyList(),
            status = if (it.inbound) MessageStatus.RECEIVED else MessageStatus.DELIVERED,
            sentAt = System.currentTimeMillis() - it.agoMs,
            attempt = 1,
        )
    }
}
