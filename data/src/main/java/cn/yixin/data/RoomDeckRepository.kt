package cn.yixin.data

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.yixin.core.Category
import cn.yixin.core.DeckState
import cn.yixin.core.Draft
import cn.yixin.core.FocusProgress
import cn.yixin.core.Preferences
import cn.yixin.core.Repository
import cn.yixin.core.Task
import cn.yixin.core.add
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RoomDeckRepository internal constructor(
    private val database: YixinDatabase,
    private val newId: () -> String,
) : Repository, AutoCloseable {
    constructor(context: Context, databaseName: String = "yixin.db", newId: () -> String) : this(
        Room.databaseBuilder(context.applicationContext, YixinDatabase::class.java, databaseName)
            .addMigrations(caldavMigration, caldavCursorMigration).build(),
        newId,
    )

    private val dao = database.deck()
    private val mutex = Mutex()
    private val committed = MutableStateFlow<DeckState?>(null)
    private var calDavMetadata: CalDavMetadata? = null
    override val state = committed.asStateFlow()

    override suspend fun open() {
        if (committed.value != null) return
        mutex.withLock {
            if (committed.value != null) return
            val existing = dao.device()
            committed.value = if (existing != null) dao.read(existing)
            else database.withTransaction {
                val device = dao.device()
                if (device != null) dao.read(device)
                else {
                    check(!dao.hasDeckData()) { "数据库缺少数据集信息。" }
                    val initial = DeckState(newId())
                    dao.persist(null, initial)
                    initial
                }
            }
        }
    }

    override suspend fun change(transform: (DeckState) -> DeckState): DeckState = locked { previous ->
        val next = transform(previous)
        if (previous == next) next else commit(previous) { next to next }
    }

    suspend fun addTask(id: String, draft: Draft, at: Long, scope: String?) {
        if (scope == null) {
            change { it.add(id, draft, at) }
            return
        }
        val binding = CalDavBinding(id, scope, id)
        locked { previous ->
            val cached = calDavMetadata
            val nextCache = applyBindingDelta(cached, scope, updates = listOf(binding))
            calDavMetadata = null
            commit(previous) {
                putBinding(binding)
                previous.add(id, draft, at) to Unit
            }
            calDavMetadata = nextCache
        }
    }

    suspend fun deleteTask(id: String): Unit = locked { previous ->
        val cached = calDavMetadata
        val row = dao.binding(id)
        val next = previous.withoutTask(id)
        val discardBinding = row != null && row.base == null && row.sent == null
        if (row != null && (discardBinding || !row.deleting)) {
            val nextCache = if (discardBinding) applyBindingDelta(cached, row.scope, removals = listOf(id))
            else applyBindingDelta(cached, row.scope, updates = listOf(row.copy(deleting = true)))
            calDavMetadata = null
            commit(previous) {
                if (discardBinding) removeBindings(listOf(id)) else markBindingDeleting(id)
                next to Unit
            }
            calDavMetadata = nextCache
        } else if (next !== previous) {
            commit(previous) { next to Unit }
        }
        Unit
    }

    internal suspend fun syncSnapshot(scope: String) = locked { deck ->
        val metadata = calDavMetadata?.takeIf { it.scope == scope }
            ?: CalDavMetadata(scope, dao.bindings(scope), dao.cursor(scope)).also { calDavMetadata = it }
        CalDavSnapshot(deck, metadata)
    }

    internal suspend fun <T> reconcileSync(
        scope: String,
        reconcile: (DeckState, List<CalDavBinding>) -> CalDavReconciliation<T>,
    ): T = locked { previous ->
        // A local write may have changed the bindings while the network request was in flight.
        val cached = calDavMetadata?.takeIf { it.scope == scope }
        val changes = reconcile(previous, cached?.bindings ?: dao.bindings(scope))
        val bindingsChanged = changes.updates.isNotEmpty() || changes.removals.isNotEmpty()
        val cursor = changes.cursor
        if (!bindingsChanged && cursor == null && previous == changes.deck) return@locked changes.result

        val nextCache = applyBindingDelta(cached, scope, changes.updates, changes.removals, cursor)
        if (bindingsChanged || cursor != null) calDavMetadata = null
        val result = commit(previous) {
            if (changes.updates.isNotEmpty()) putBindings(changes.updates)
            for (ids in changes.removals.chunked(SQLITE_BATCH_SIZE)) removeBindings(ids)
            if (cursor != null) putCursor(cursor)
            changes.deck to changes.result
        }
        if (nextCache != null) calDavMetadata = nextCache
        result
    }

    private fun applyBindingDelta(
        cached: CalDavMetadata?,
        scope: String,
        updates: List<CalDavBinding> = emptyList(),
        removals: Collection<String> = emptyList(),
        cursor: CalDavCursor? = null,
    ): CalDavMetadata? {
        if (cached == null) return null
        if (cached.scope != scope) return cached
        val bindings = if (updates.isEmpty() && removals.isEmpty()) cached.bindings else {
            val byId = cached.bindings.associateByTo(linkedMapOf(), CalDavBinding::taskId)
            removals.forEach(byId::remove)
            for (binding in updates) {
                if (binding.scope == scope) byId[binding.taskId] = binding
                else byId.remove(binding.taskId)
            }
            byId.values.toList()
        }
        return CalDavMetadata(scope, bindings, cursor ?: cached.cursor)
    }

    private suspend fun <T> locked(action: suspend (DeckState) -> T): T = withContext(Dispatchers.Default) {
        mutex.withLock { action(checkNotNull(committed.value)) }
    }

    private suspend fun <T> commit(previous: DeckState, transform: suspend DeckDao.() -> Pair<DeckState, T>): T =
        withContext(NonCancellable) {
            val (next, result) = database.withTransaction {
                val outcome = dao.transform()
                if (previous != outcome.first) dao.persist(previous, outcome.first)
                outcome
            }
            committed.value = next
            result
        }

    override fun close() = database.close()
}

internal data class CalDavMetadata(val scope: String, val bindings: List<CalDavBinding>, val cursor: CalDavCursor?)
internal data class CalDavSnapshot(val deck: DeckState, val metadata: CalDavMetadata)
internal data class CalDavReconciliation<T>(
    val deck: DeckState,
    val updates: List<CalDavBinding>,
    val removals: List<String>,
    val cursor: CalDavCursor?,
    val result: T,
)

private suspend fun DeckDao.read(device: DeviceRow) = DeckState(
    datasetId = device.datasetId,
    tasks = tasks().map { it.toTask() },
    categories = categories().map { Category(it.id, it.name, it.color, it.deleted) },
    manualOrder = order().map { it.taskId },
    currentId = device.currentId,
    pinnedId = device.pinnedId,
    shuffleSeed = device.shuffleSeed,
    preferences = Preferences(
        device.theme, device.sortMode, device.ritual, device.homeView,
        device.focusMode, device.focusMinutes, device.focusStyle, device.reduceMotion,
    ),
    progress = progress().map { FocusProgress(it.taskId, it.mode, it.durationMs, it.elapsedMs) },
)

private suspend fun DeckDao.persist(previous: DeckState?, next: DeckState) {
    val removedCategories = if (previous?.categories !== next.categories) {
        val oldRows = previous?.categories.orEmpty().mapIndexed { index, item -> item.toRow(index) }
        val newRows = next.categories.mapIndexed { index, item -> item.toRow(index) }
        val rows = rowChanges(oldRows, newRows, CategoryRow::id) { it }
        if (rows.inserts.isNotEmpty()) insertCategories(rows.inserts)
        if (rows.updates.isNotEmpty()) updateCategories(rows.updates)
        rows.removedIds
    } else emptySet()
    val removedTasks = if (previous?.tasks !== next.tasks) {
        val rows = rowChanges(previous?.tasks.orEmpty(), next.tasks, Task::id, Task::toRow)
        if (rows.inserts.isNotEmpty()) insertTasks(rows.inserts)
        if (rows.updates.isNotEmpty()) updateTasks(rows.updates)
        rows.removedIds
    } else emptySet()
    if (previous?.manualOrder != next.manualOrder) {
        val oldRows = previous?.manualOrder.orEmpty().mapIndexed { index, id -> OrderRow(id, index) }
        val newRows = next.manualOrder.mapIndexed { index, id -> OrderRow(id, index) }
        val rows = rowChanges(oldRows, newRows, OrderRow::taskId) { it }
        if (rows.inserts.isNotEmpty()) insertOrder(rows.inserts)
        if (rows.updates.isNotEmpty()) updateOrder(rows.updates)
        for (ids in rows.removedIds.chunked(SQLITE_BATCH_SIZE)) removeOrder(ids)
    }
    if (previous?.progress !== next.progress) {
        persistProgress(previous?.progress.orEmpty(), next.progress)
    }
    for (ids in removedTasks.chunked(SQLITE_BATCH_SIZE)) removeTasks(ids)
    for (ids in removedCategories.chunked(SQLITE_BATCH_SIZE)) removeCategories(ids)
    val device = next.toDevice()
    if (previous == null) insertDevice(device)
    else if (previous.toDevice() != device) updateDevice(device)
}

internal const val SQLITE_BATCH_SIZE = 500

private suspend fun DeckDao.persistProgress(previous: List<FocusProgress>, next: List<FocusProgress>) {
    val rows = rowChanges(previous, next, FocusProgress::taskId, FocusProgress::toRow)
    for (ids in rows.removedIds.chunked(SQLITE_BATCH_SIZE)) removeProgress(ids)
    if (rows.inserts.isNotEmpty()) insertProgress(rows.inserts)
    if (rows.updates.isNotEmpty()) updateProgress(rows.updates)
}

private class RowChanges<R>(val inserts: List<R>, val updates: List<R>, val removedIds: Set<String>)

private fun <T : Any, R> rowChanges(previous: List<T>, next: List<T>, id: (T) -> String, toRow: (T) -> R): RowChanges<R> {
    val previousById = previous.associateByTo(mutableMapOf(), id)
    val inserts = mutableListOf<R>()
    val updates = mutableListOf<R>()
    for (item in next) {
        val old = previousById.remove(id(item))
        if (old == null) inserts.add(toRow(item))
        else if (old != item) updates.add(toRow(item))
    }
    return RowChanges(inserts, updates, previousById.keys)
}

private fun FocusProgress.toRow() = ProgressRow(taskId, mode, durationMs, elapsedMs)
private fun Category.toRow(position: Int) = CategoryRow(id, name, color, deleted, position)
private fun Task.toRow() = TaskRow(id, title, note, dueDate, estimatedMinutes, energy, category, createdAt, updatedAt, completedAt)
private fun TaskRow.toTask() = Task(id, title, note, dueDate, estimatedMinutes, energy, category, createdAt, updatedAt, completedAt)

private fun DeckState.toDevice() = DeviceRow(
    datasetId = datasetId, currentId = currentId, pinnedId = pinnedId, shuffleSeed = shuffleSeed,
    theme = preferences.theme, sortMode = preferences.sortMode, ritual = preferences.ritual,
    homeView = preferences.homeView, focusMode = preferences.focusMode, focusMinutes = preferences.focusMinutes,
    focusStyle = preferences.focusStyle, reduceMotion = preferences.reduceMotion,
)

internal val caldavMigration = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `caldav_tasks` (
                `taskId` TEXT NOT NULL, `scope` TEXT NOT NULL, `uid` TEXT NOT NULL, `href` TEXT, `etag` TEXT,
                `deleting` INTEGER NOT NULL, `base_title` TEXT, `base_note` TEXT, `base_due` TEXT,
                `base_completed` INTEGER, `sent_title` TEXT, `sent_note` TEXT, `sent_due` TEXT,
                `sent_completed` INTEGER, PRIMARY KEY(`taskId`))""".trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_caldav_tasks_scope_uid` ON `caldav_tasks` (`scope`, `uid`)")
    }
}

internal val caldavCursorMigration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `caldav_cursors` (`scope` TEXT NOT NULL, `token` TEXT, " +
                "`checkedAt` INTEGER NOT NULL, PRIMARY KEY(`scope`))",
        )
    }
}

internal fun DeckState.withoutTask(id: String): DeckState {
    if (task(id) == null) return this
    val next = copy(
        tasks = tasks.filterNot { it.id == id },
        manualOrder = manualOrder.filterNot { it == id },
        progress = progress.filterNot { it.taskId == id },
        pinnedId = pinnedId.takeUnless { it == id },
    )
    return if (currentId == id) next.copy(currentId = next.current()?.id) else next
}
