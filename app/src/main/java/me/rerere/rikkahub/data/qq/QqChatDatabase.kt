package me.rerere.rikkahub.data.qq

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import me.rerere.rikkahub.data.db.SQLiteConfiguration

/**
 * Maps a QQ chat key (e.g. `ob:p:123456`, `ob:g:987654`, `qq:c2c:openid`, `qq:group:openid`)
 * to an in-app RikkaHub conversation UUID so multi-turn context persists across messages.
 */
@Entity(tableName = "qq_chats")
data class QqChatEntity(
    @androidx.room.PrimaryKey val chatKey: String,
    val conversationId: String,
    val displayLabel: String = "",
    val createdAtMs: Long,
    val lastMessageAtMs: Long,
)

@Dao
interface QqChatDao {
    @Query("SELECT * FROM qq_chats WHERE chatKey = :chatKey LIMIT 1")
    suspend fun getByChatKey(chatKey: String): QqChatEntity?

    @Query("SELECT * FROM qq_chats WHERE conversationId = :conversationId LIMIT 1")
    suspend fun getByConversationId(conversationId: String): QqChatEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: QqChatEntity)

    @Query("DELETE FROM qq_chats WHERE chatKey = :chatKey")
    suspend fun deleteByChatKey(chatKey: String)

    @Query("UPDATE qq_chats SET lastMessageAtMs = :ms WHERE chatKey = :chatKey")
    suspend fun touch(chatKey: String, ms: Long)
}

/**
 * Dedicated Room database for QQ Bot chat mappings (`qq_bot.db`).
 * Kept separate from [me.rerere.rikkahub.data.db.AppDatabase] so AppDatabase's pinned
 * schema version/identity hash (tested by `ImportedDatabaseReconcilerTest`) remains untouched.
 */
@Database(
    entities = [QqChatEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class QqBotDatabase : RoomDatabase() {
    abstract fun qqChatDao(): QqChatDao
}

internal object QqBotDatabaseFactory {
    const val DATABASE_NAME = "qq_bot.db"

    fun create(context: Context, name: String = DATABASE_NAME): QqBotDatabase =
        Room.databaseBuilder(context, QqBotDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .openHelperFactory(SQLiteConfiguration.openHelperFactory(context))
            .build()
}

class QqChatRepository(private val dao: QqChatDao) {
    suspend fun getByChatKey(chatKey: String): QqChatEntity? = dao.getByChatKey(chatKey)
    suspend fun getByConversationId(conversationId: String): QqChatEntity? =
        dao.getByConversationId(conversationId)
    suspend fun upsert(row: QqChatEntity) = dao.upsert(row)
    suspend fun deleteByChatKey(chatKey: String) = dao.deleteByChatKey(chatKey)
    suspend fun touch(chatKey: String, ms: Long) = dao.touch(chatKey, ms)
}
