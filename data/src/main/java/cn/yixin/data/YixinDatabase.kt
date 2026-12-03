package cn.yixin.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.Upsert
import cn.yixin.core.Energy
import cn.yixin.core.FocusMode
import cn.yixin.core.FocusStyle
import cn.yixin.core.HomeView
import cn.yixin.core.Mood
import cn.yixin.core.Ritual
import cn.yixin.core.Sort
import cn.yixin.core.TagColor

@Entity(tableName = "categories")
internal data class CategoryRow(
    @PrimaryKey val id: String,
    val name: String,
    val color: TagColor,
    val deleted: Boolean,
    val position: Int,
)

@Entity(
    tableName = "tasks",
    foreignKeys = [ForeignKey(entity = CategoryRow::class, parentColumns = ["id"], childColumns = ["category"])],
    indices = [Index("category")],
)
internal data class TaskRow(
    @PrimaryKey val id: String,
    val title: String,
    val note: String,
    val dueDate: String?,
    val estimatedMinutes: Int?,
    val energy: Energy,
    val category: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long?,
)

@Entity(
    tableName = "manual_order",
    foreignKeys = [ForeignKey(entity = TaskRow::class, parentColumns = ["id"], childColumns = ["taskId"])],
)
internal data class OrderRow(@PrimaryKey val taskId: String, val position: Int)

@Entity(tableName = "device_state")
internal data class DeviceRow(
    @PrimaryKey val slot: Int = 0,
    val datasetId: String,
    val currentId: String?,
    val pinnedId: String?,
    val shuffleSeed: Long,
    val theme: Mood,
    val sortMode: Sort,
    val ritual: Ritual,
    val homeView: HomeView,
    val focusMode: FocusMode,
    val focusMinutes: Int,
    val focusStyle: FocusStyle,
    val reduceMotion: Boolean,
)

@Entity(
    tableName = "focus_progress",
    foreignKeys = [ForeignKey(entity = TaskRow::class, parentColumns = ["id"], childColumns = ["taskId"])],
)
internal data class ProgressRow(
    @PrimaryKey val taskId: String,
    val mode: FocusMode,
    val durationMs: Long,
    val elapsedMs: Long,
)

@Entity(tableName = "caldav_tasks", indices = [Index(value = ["scope", "uid"], unique = true)])
internal data class CalDavBinding(
    @PrimaryKey val taskId: String,
    val scope: String,
    val uid: String,
    val href: String? = null,
    val etag: String? = null,
    @Embedded(prefix = "base_") val base: SyncFields? = null,
    @Embedded(prefix = "sent_") val sent: SyncFields? = null,
    val deleting: Boolean = false,
)

@Entity(tableName = "caldav_cursors")
internal data class CalDavCursor(
    @PrimaryKey val scope: String,
    val token: String?,
    val checkedAt: Long,
)

@Dao
internal interface DeckDao {
    @Query("SELECT * FROM device_state WHERE slot = 0")
    suspend fun device(): DeviceRow?

    @Query("SELECT EXISTS(SELECT 1 FROM tasks) OR EXISTS(SELECT 1 FROM categories)")
    suspend fun hasDeckData(): Boolean

    @Query("SELECT * FROM categories ORDER BY position")
    suspend fun categories(): List<CategoryRow>

    @Query("SELECT * FROM tasks ORDER BY createdAt, id")
    suspend fun tasks(): List<TaskRow>

    @Query("SELECT * FROM manual_order ORDER BY position")
    suspend fun order(): List<OrderRow>

    @Query("SELECT * FROM focus_progress ORDER BY taskId")
    suspend fun progress(): List<ProgressRow>

    @Query("SELECT * FROM caldav_tasks WHERE scope = :scope")
    suspend fun bindings(scope: String): List<CalDavBinding>

    @Query("SELECT * FROM caldav_cursors WHERE scope = :scope")
    suspend fun cursor(scope: String): CalDavCursor?

    @Query("SELECT * FROM caldav_tasks WHERE taskId = :id")
    suspend fun binding(id: String): CalDavBinding?

    @Upsert suspend fun putBinding(binding: CalDavBinding)
    @Upsert suspend fun putBindings(bindings: List<CalDavBinding>)
    @Upsert suspend fun putCursor(cursor: CalDavCursor)

    @Query("DELETE FROM caldav_tasks WHERE taskId IN (:ids)")
    suspend fun removeBindings(ids: List<String>)

    @Query("UPDATE caldav_tasks SET deleting = 1 WHERE taskId = :id")
    suspend fun markBindingDeleting(id: String)

    @Query("DELETE FROM caldav_tasks WHERE taskId = :id AND deleting = 1")
    suspend fun removeDeletingBinding(id: String)

    @Query("DELETE FROM manual_order WHERE taskId IN (:ids)")
    suspend fun removeOrder(ids: List<String>)

    @Query("DELETE FROM tasks WHERE id IN (:ids)")
    suspend fun removeTasks(ids: List<String>)

    @Insert suspend fun insertDevice(device: DeviceRow)
    @Update suspend fun updateDevice(device: DeviceRow)
    @Insert suspend fun insertCategories(categories: List<CategoryRow>)
    @Update suspend fun updateCategories(categories: List<CategoryRow>)
    @Insert suspend fun insertTasks(tasks: List<TaskRow>)
    @Update suspend fun updateTasks(tasks: List<TaskRow>)
    @Insert suspend fun insertOrder(order: List<OrderRow>)
    @Update suspend fun updateOrder(order: List<OrderRow>)
    @Insert suspend fun insertProgress(progress: List<ProgressRow>)
    @Update suspend fun updateProgress(progress: List<ProgressRow>)

    @Query("DELETE FROM categories WHERE id IN (:ids)")
    suspend fun removeCategories(ids: List<String>)

    @Query("DELETE FROM focus_progress WHERE taskId IN (:ids)")
    suspend fun removeProgress(ids: List<String>)
}

@Database(
    entities = [
        CategoryRow::class, TaskRow::class, OrderRow::class, DeviceRow::class, ProgressRow::class,
        CalDavBinding::class, CalDavCursor::class,
    ],
    version = 3,
    exportSchema = true,
)
internal abstract class YixinDatabase : RoomDatabase() {
    abstract fun deck(): DeckDao
}
