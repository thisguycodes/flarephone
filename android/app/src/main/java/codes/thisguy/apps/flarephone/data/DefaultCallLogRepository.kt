package codes.thisguy.apps.flarephone.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class DefaultCallLogRepository(db: AppDatabase) : CallLogRepository {
    private val dao = db.callDao()

    override val calls: Flow<List<CallRecord>> = dao.observeAll().map { rows -> rows.map { it.toRecord() } }

    override suspend fun upsert(record: CallRecord) = dao.upsert(record.toEntity())

    override suspend fun findByTelecomId(telecomId: String): CallRecord? = dao.byTelecomId(telecomId)?.toRecord()

    override suspend fun hasEnded(callId: String): Boolean = dao.hasEnded(callId)
}

private fun CallEntity.toRecord() = CallRecord(
    callId = callId,
    telecomId = telecomId,
    lineId = lineId,
    direction = direction,
    remoteNumber = remoteNumber,
    displayName = displayName,
    startedAt = startedAt,
    answeredAt = answeredAt,
    endedAt = endedAt,
    endReason = endReason,
)

private fun CallRecord.toEntity() = CallEntity(
    callId = callId,
    telecomId = telecomId,
    lineId = lineId,
    direction = direction,
    remoteNumber = remoteNumber,
    displayName = displayName,
    startedAt = startedAt,
    answeredAt = answeredAt,
    endedAt = endedAt,
    endReason = endReason,
)
