package lab.cal.mobile.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "conversations", indices = [Index("modelId"), Index("updatedAt")])
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val modelId: String,
    val createdAt: Long,
    val updatedAt: Long,
)

object MessageStatus {
    const val DONE = "done"
    const val GENERATING = "generating"
    const val CANCELLED = "cancelled"
    const val INTERRUPTED = "interrupted"   // app encerrado durante a geração
    const val ERROR = "error"
}

object MessageRole {
    const val USER = "user"
    const val ASSISTANT = "assistant"
    const val NOTICE = "notice"             // aviso do app (ex.: histórico truncado); nunca vai ao modelo
}

@Entity(
    tableName = "messages",
    foreignKeys = [ForeignKey(entity = ConversationEntity::class, parentColumns = ["id"], childColumns = ["conversationId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("conversationId")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: Long,
    val role: String,
    val content: String,
    val modelId: String?,
    val createdAt: Long,
    val status: String = MessageStatus.DONE,
    val tokenCount: Int? = null,
    val attachmentName: String? = null,
    val attachmentText: String? = null,
    val statsJson: String? = null,
    val sourcesJson: String? = null,     // fontes da busca na web usadas nesta resposta (v2)
    val agentJson: String? = null,       // etapas do modo agente: código, execução, testes (v2)
)

@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
    val enabled: Boolean = true,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "models")
data class ModelEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val filePath: String,
    val originalName: String,
    val sizeBytes: Long,
    val architecture: String,
    val quantization: String,
    val paramCount: Long,
    val contextLength: Long?,
    val blockCount: Long?,
    val kvBytesPerToken: Long?,
    val hasChatTemplate: Boolean,
    val slot: String?,                 // "cal-0.5" quando atribuído ao CAL 0.5
    val importedAt: Long,
)

@Entity(tableName = "usage", indices = [Index("timestamp"), Index("modelId"), Index("conversationId")])
data class UsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: Long?,
    val modelId: String,
    val timestamp: Long,
    val inputTokens: Int,
    val reusedTokens: Int,
    val outputTokens: Int,
    val ttftMs: Long,
    val durationMs: Long,
    val tokensPerSecond: Double,
    val contextUsed: Int,
    val contextSize: Int,
    val stopReason: String,
)

data class ConversationRow(
    val id: Long,
    val title: String,
    val modelId: String,
    val updatedAt: Long,
    val messageCount: Int,
)

data class UsageTotals(
    val generations: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    val durationMs: Long,
)

data class ModelUsageRow(val modelId: String, val inputTokens: Long, val outputTokens: Long, val generations: Int)

@Dao
interface ConversationDao {
    @Insert
    suspend fun insert(c: ConversationEntity): Long

    @Query("UPDATE conversations SET title = :title, updatedAt = :now WHERE id = :id")
    suspend fun rename(id: Long, title: String, now: Long)

    @Query("UPDATE conversations SET updatedAt = :now WHERE id = :id")
    suspend fun touch(id: Long, now: Long)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun get(id: Long): ConversationEntity?

    @Query(
        """SELECT c.id, c.title, c.modelId, c.updatedAt,
           (SELECT COUNT(*) FROM messages m WHERE m.conversationId = c.id AND m.role != 'notice') AS messageCount
           FROM conversations c
           WHERE (:modelId IS NULL OR c.modelId = :modelId)
             AND (:q = '' OR c.title LIKE '%' || :q || '%'
                  OR EXISTS (SELECT 1 FROM messages m WHERE m.conversationId = c.id AND m.content LIKE '%' || :q || '%'))
           ORDER BY c.updatedAt DESC"""
    )
    fun observe(q: String, modelId: String?): Flow<List<ConversationRow>>
}

@Dao
interface MessageDao {
    @Insert
    suspend fun insert(m: MessageEntity): Long

    @Update
    suspend fun update(m: MessageEntity)

    @Query("UPDATE messages SET content = :content, status = :status WHERE id = :id")
    suspend fun updateContent(id: Long, content: String, status: String)

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun get(id: Long): MessageEntity?

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM messages WHERE conversationId = :cid AND id > :afterId")
    suspend fun deleteAfter(cid: Long, afterId: Long)

    @Query("SELECT * FROM messages WHERE conversationId = :cid ORDER BY id")
    fun observe(cid: Long): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :cid ORDER BY id")
    suspend fun list(cid: Long): List<MessageEntity>

    /** Recuperação após encerramento inesperado: gerações pela metade viram "interrompidas". */
    @Query("UPDATE messages SET status = 'interrupted' WHERE status = 'generating'")
    suspend fun markInterrupted(): Int
}

@Dao
interface MemoryDao {
    @Insert
    suspend fun insert(m: MemoryEntity): Long

    @Update
    suspend fun update(m: MemoryEntity)

    @Delete
    suspend fun delete(m: MemoryEntity)

    @Query("SELECT * FROM memories ORDER BY id")
    fun observe(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE enabled = 1 ORDER BY id")
    suspend fun enabled(): List<MemoryEntity>
}

@Dao
interface ModelDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(m: ModelEntity)

    @Query("DELETE FROM models WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT * FROM models ORDER BY importedAt DESC")
    fun observe(): Flow<List<ModelEntity>>

    @Query("SELECT * FROM models WHERE id = :id")
    suspend fun get(id: String): ModelEntity?

    @Query("SELECT * FROM models WHERE slot = :slot LIMIT 1")
    suspend fun bySlot(slot: String): ModelEntity?

    @Query("UPDATE models SET slot = NULL WHERE slot = :slot")
    suspend fun clearSlot(slot: String)

    @Query("UPDATE models SET slot = :slot WHERE id = :id")
    suspend fun setSlot(id: String, slot: String)
}

@Dao
interface UsageDao {
    @Insert
    suspend fun insert(u: UsageEntity): Long

    @Query("SELECT COUNT(*) AS generations, COALESCE(SUM(inputTokens),0) AS inputTokens, COALESCE(SUM(outputTokens),0) AS outputTokens, COALESCE(SUM(durationMs),0) AS durationMs FROM usage WHERE timestamp >= :since")
    fun totalsSince(since: Long): Flow<UsageTotals>

    @Query("SELECT COUNT(*) AS generations, COALESCE(SUM(inputTokens),0) AS inputTokens, COALESCE(SUM(outputTokens),0) AS outputTokens, COALESCE(SUM(durationMs),0) AS durationMs FROM usage WHERE conversationId = :cid")
    fun totalsForConversation(cid: Long): Flow<UsageTotals>

    @Query("SELECT COALESCE(SUM(outputTokens),0) FROM usage WHERE timestamp >= :since")
    suspend fun outputSince(since: Long): Long

    @Query("SELECT modelId, COALESCE(SUM(inputTokens),0) AS inputTokens, COALESCE(SUM(outputTokens),0) AS outputTokens, COUNT(*) AS generations FROM usage GROUP BY modelId")
    fun byModel(): Flow<List<ModelUsageRow>>

    @Query("SELECT * FROM usage ORDER BY id DESC LIMIT 1")
    fun latest(): Flow<UsageEntity?>

    @Query("DELETE FROM usage")
    suspend fun clear()
}

@Database(
    entities = [ConversationEntity::class, MessageEntity::class, MemoryEntity::class, ModelEntity::class, UsageEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class CalDatabase : RoomDatabase() {
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun memories(): MemoryDao
    abstract fun models(): ModelDao
    abstract fun usage(): UsageDao

    companion object {
        /** v1 -> v2: fontes da web e etapas do agente nas mensagens. Nada é apagado. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `sourcesJson` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `agentJson` TEXT")
            }
        }

        fun open(context: Context, name: String = "cal.db"): CalDatabase =
            Room.databaseBuilder(context, CalDatabase::class.java, name).addMigrations(MIGRATION_1_2).build()
    }
}
