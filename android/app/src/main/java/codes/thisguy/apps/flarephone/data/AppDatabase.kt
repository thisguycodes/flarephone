package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        CallEntity::class, ConversationEntity::class, MessageEntity::class, AttachmentEntity::class,
        SyncStateEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun callDao(): CallDao
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun syncStateDao(): SyncStateDao

    companion object {
        private const val NAME = "flarephone.db"

        @Volatile
        private var instance: AppDatabase? = null

        /** Process-wide instance; repeated calls return the same database. */
        fun create(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, NAME)
                    .build()
                    .also { instance = it }
            }
    }
}
