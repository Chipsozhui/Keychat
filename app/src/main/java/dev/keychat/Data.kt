package dev.keychat

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** Состояние контакта. Писать/звонить можно только при OK (оба подтвердили друг друга). */
object St {
    const val OUT = 1       // я отправил запрос, жду ответа
    const val IN = 2        // мне прислали запрос, я ещё не решил
    const val OK = 3        // взаимные контакты
    const val BLOCKED = 4   // я отклонил запрос (скрыт из списка)
    const val DECLINED = 5  // мой запрос отклонили
    const val REMOVED = 6   // собеседник удалил меня из контактов
}

/** kind: 0 текст, 1 фото, 2 запись о звонке. status: 0 отправляется, 1 доставлено, 2 не доставлено. */
@Entity(tableName = "messages", indices = [Index("peer")])
data class Msg(
    @PrimaryKey val id: String,
    val peer: String,
    val outgoing: Boolean,
    val kind: Int,
    val text: String,
    val imagePath: String?,
    val ts: Long,
    val status: Int,
)

@Entity(tableName = "peers")
data class Peer(
    @PrimaryKey val id: String,
    val name: String,
    val lastTs: Long,
    val unread: Int,
    val preview: String,
    val status: Int,
)

fun Peer.title() = name.ifBlank { Ids.short(id) }

@Dao
interface ChatDao {
    @Query("SELECT * FROM peers WHERE status<>4 ORDER BY lastTs DESC") fun peers(): Flow<List<Peer>>
    @Query("SELECT * FROM peers WHERE id=:id") fun peerFlow(id: String): Flow<Peer?>
    @Query("SELECT * FROM peers WHERE id=:id") suspend fun peer(id: String): Peer?
    @Query("SELECT * FROM peers WHERE status=:st") suspend fun peersWith(st: Int): List<Peer>
    @Query("SELECT * FROM messages WHERE peer=:peer ORDER BY ts") fun messages(peer: String): Flow<List<Msg>>
    @Query("SELECT m.* FROM messages m JOIN peers p ON p.id=m.peer WHERE m.outgoing=1 AND m.status=0 AND m.kind<2 AND p.status=3 ORDER BY m.ts")
    suspend fun pending(): List<Msg>
    @Query("SELECT * FROM messages WHERE peer=:peer AND imagePath IS NOT NULL") suspend fun photos(peer: String): List<Msg>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(m: Msg): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun addPeer(p: Peer)
    @Query("UPDATE messages SET status=1 WHERE id=:id") suspend fun delivered(id: String)
    @Query("UPDATE messages SET status=2 WHERE peer=:peer AND outgoing=1 AND status=0 AND kind<2") suspend fun failPending(peer: String)
    @Query("UPDATE peers SET status=:st WHERE id=:id") suspend fun setStatus(id: String, st: Int)
    @Query("UPDATE peers SET lastTs=:ts, preview=:preview, unread=unread+:unread WHERE id=:id")
    suspend fun touch(id: String, ts: Long, preview: String, unread: Int)
    @Query("UPDATE peers SET unread=0 WHERE id=:id") suspend fun markRead(id: String)
    @Query("UPDATE peers SET name=:name WHERE id=:id") suspend fun rename(id: String, name: String)
    @Query("DELETE FROM messages WHERE peer=:id") suspend fun deleteMessages(id: String)
    @Query("DELETE FROM peers WHERE id=:id") suspend fun deletePeer(id: String)
}

@Database(entities = [Msg::class, Peer::class], version = 1, exportSchema = false)
abstract class Db : RoomDatabase() { abstract fun dao(): ChatDao }
