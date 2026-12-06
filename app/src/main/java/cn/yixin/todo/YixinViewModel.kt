package cn.yixin.todo

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.yixin.core.Backup
import cn.yixin.core.Category
import cn.yixin.core.Completion
import cn.yixin.core.DeckState
import cn.yixin.core.Draft
import cn.yixin.core.FocusProgress
import cn.yixin.core.HomeView
import cn.yixin.core.ImportOptions
import cn.yixin.core.ImportPreview
import cn.yixin.core.Preferences
import cn.yixin.core.Ritual
import cn.yixin.core.RunningFocus
import cn.yixin.core.Sort
import cn.yixin.core.addCategory
import cn.yixin.core.cardsFor
import cn.yixin.core.complete
import cn.yixin.core.currentCard
import cn.yixin.core.decodeBackup
import cn.yixin.core.deleteCategory
import cn.yixin.core.draw
import cn.yixin.core.edit
import cn.yixin.core.encodeBackup
import cn.yixin.core.maxBackupBytes
import cn.yixin.core.merge
import cn.yixin.core.navigate
import cn.yixin.core.newProgress
import cn.yixin.core.preview
import cn.yixin.core.restore
import cn.yixin.core.saveProgress
import cn.yixin.core.select
import cn.yixin.core.togglePin
import cn.yixin.data.CalDavCollection
import cn.yixin.data.CalDavConflict
import cn.yixin.data.CalDavConflictPolicy
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface Screen {
    data object Home : Screen
    data object Settings : Screen
    data object Stack : Screen
    data object Archive : Screen
    data object Categories : Screen
    data object Backups : Screen
    data object CalDav : Screen
    data class Detail(val id: String) : Screen
    data class Editor(val id: String?, val defaultDueDate: String? = null) : Screen
    data class Draw(val ids: List<String>, val deal: Long) : Screen
    data class Focus(val id: String) : Screen
    data class Review(val backup: Backup, val baseline: DeckState, val preview: ImportPreview) : Screen
}

sealed interface Feedback {
    data class Message(val text: String) : Feedback
    data class Completed(val token: Completion, val ritual: Ritual) : Feedback
    data class Share(val intent: Intent) : Feedback
}

class YixinViewModel(app: Application) : AndroidViewModel(app) {
    private val application = app as YixinApplication
    private val repo = application.repository
    private val calDav = application.calDav
    val syncStatus = calDav.state
    val state = repo.state
    private val pages = MutableStateFlow<List<Screen>>(listOf(Screen.Home))
    val screens = pages.asStateFlow()
    private val localDate = MutableStateFlow(LocalDate.now().toString())
    val today = localDate.asStateFlow()
    private val active = MutableStateFlow<RunningFocus?>(null)
    val running = active.asStateFlow()
    private val bootError = MutableStateFlow<String?>(null)
    val startupError = bootError.asStateFlow()
    private val progress = MutableStateFlow(false)
    val busy = progress.asStateFlow()
    private val events = Channel<Feedback>(Channel.UNLIMITED)
    val feedback = events.receiveAsFlow()
    private val actions = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var foreground = false
    private var foregroundSync: Job? = null
    private var editorBaseline: Draft? = null
    private val syncRequests = Channel<Unit>(Channel.CONFLATED)
    private var deal = 0L

    init {
        application.scope.launch {
            openStore()
            for (action in actions) {
                try {
                    action()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    message(if (error is IllegalArgumentException) error.message ?: "输入无效。" else "操作失败，请重试。")
                }
            }
        }
        viewModelScope.launch {
            state.collect { deck ->
                if (deck != null) {
                    val taskId = when (val top = pages.value.last()) {
                        is Screen.Detail -> top.id
                        is Screen.Editor -> top.id
                        is Screen.Focus -> top.id
                        else -> null
                    }
                    if (taskId != null && deck.task(taskId) == null) {
                        if (active.value?.base?.taskId == taskId) active.value = null
                        pop()
                    } else if (deck.task(taskId)?.completedAt != null &&
                        (pages.value.last() is Screen.Focus || pages.value.last() is Screen.Detail)
                    ) {
                        active.value = null
                        pop()
                    }
                }
            }
        }
        viewModelScope.launch {
            active.collectLatest { session ->
                if (session == null) return@collectLatest
                while (true) {
                    delay(4_000)
                    requestCheckpoint(session)
                }
            }
        }
    }

    fun retry() = dispatch { openStore() }

    private suspend fun openStore() {
        try {
            bootError.value = null
            repo.open()
            calDav.open()
            if (foreground) syncRequests.trySend(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            bootError.value = "暂时无法打开本地数据库。已保留原有数据。"
        }
    }

    fun refreshToday() { localDate.value = LocalDate.now().toString() }

    fun foreground() {
        refreshToday()
        if (foreground) return
        foreground = true
        foregroundSync = viewModelScope.launch {
            var interval = 60_000L
            syncRequests.tryReceive()
            refreshCalDavInForeground()
            while (true) {
                val requested = withTimeoutOrNull(interval) { syncRequests.receive() } != null
                if (requested) {
                    delay(1_200)
                    syncRequests.tryReceive()
                    // Let a write already started in the foreground finish when the app is hidden.
                    viewModelScope.launch { refreshCalDavInForeground() }.join()
                    interval = 60_000L
                } else {
                    refreshCalDavInForeground()
                    interval = 120_000L
                }
            }
        }
    }

    private suspend fun refreshCalDavInForeground() {
        val top = pages.value.last()
        if (foreground && top !is Screen.Editor && top != Screen.CalDav) calDav.refresh()
    }

    fun discoverCalDav(url: String, username: String, secret: String) {
        viewModelScope.launch { calDav.discover(url, username, secret) }
    }

    fun connectCalDav(collection: CalDavCollection) {
        viewModelScope.launch { calDav.connect(collection) }
    }

    fun cancelCalDavDiscovery() { viewModelScope.launch { calDav.cancelDiscovery() } }

    fun disconnectCalDav() { viewModelScope.launch { calDav.disconnect() } }

    fun refreshCalDav() { viewModelScope.launch { calDav.refresh(manual = true) } }

    fun resolveCalDav(conflict: CalDavConflict, useLocal: Boolean) {
        viewModelScope.launch { calDav.resolve(conflict, useLocal) }
    }

    fun resolveAllCalDav(useLocal: Boolean) {
        viewModelScope.launch { calDav.resolveAll(useLocal) }
    }

    fun setCalDavConflictPolicy(policy: CalDavConflictPolicy) {
        viewModelScope.launch { calDav.setConflictPolicy(policy) }
    }

    fun background() {
        foreground = false
        foregroundSync?.cancel()
        foregroundSync = null
        val now = SystemClock.elapsedRealtime()
        if (pages.value.last() is Screen.Focus) pages.value = listOf(Screen.Home)
        dispatch { pause(now) }
    }

    override fun onCleared() {
        background()
        actions.close()
        super.onCleared()
    }

    fun open(screen: Screen) = dispatch {
        if (screen is Screen.Editor) {
            editorBaseline = screen.id?.let { id -> current().task(id)?.draft() ?: return@dispatch }
        }
        if (screen is Screen.Editor && pages.value.last() is Screen.Detail) replaceTop(screen)
        else push(screen)
    }

    fun back() {
        val now = SystemClock.elapsedRealtime()
        dispatch {
            val top = pages.value.last()
            if (top == Screen.Home) return@dispatch
            pop()
            if (top is Screen.Focus) pause(now)
        }
    }

    fun select(id: String, details: Boolean = false) = dispatch {
        val deck = current()
        if (!deck.canSelect(id)) return@dispatch
        repo.change { it.select(id) }
        if (details) push(Screen.Detail(id))
        else if (pages.value.last() == Screen.Stack) pop()
    }

    fun showCurrent() = dispatch {
        if (pages.value.last() != Screen.Home) return@dispatch
        val deck = current()
        val card = deck.currentCard(deck.cardsFor(today.value)) ?: return@dispatch
        if (deck.currentId != card.id) repo.change { it.select(card.id) }
        push(Screen.Detail(card.id))
    }

    fun navigateFrom(id: String, direction: Int, onSettled: (Boolean) -> Unit = {}) = dispatch {
        var switched = false
        try {
            if (pages.value.last() != Screen.Home) return@dispatch
            val previousId = current().currentId
            val deck = repo.change { it.navigate(direction, fromId = id, today = today.value) }
            switched = deck.currentId != previousId
        } finally {
            onSettled(switched)
        }
    }

    fun addToToday(id: String) = dispatch {
        refreshToday()
        val date = today.value
        val now = System.currentTimeMillis()
        val updated = repo.change { deck ->
            val task = deck.task(id)
            if (task == null || task.completedAt != null || task.dueDate == date) deck
            else deck.copy(tasks = deck.tasks.map {
                if (it.id == id) it.copy(dueDate = date, updatedAt = now) else it
            })
        }
        if (updated.task(id)?.let { it.completedAt == null && it.dueDate == date } == true) {
            syncRequests.trySend(Unit)
            message("已添加到今天")
        }
    }
    fun pin(id: String) = dispatch {
        val before = current().pinnedId
        val after = repo.change { it.togglePin(id) }.pinnedId
        if (before != after) message(if (after == null) "已松开，可以切换了" else "已钉住，安心做完这一件")
    }

    fun initialDraft(editor: Screen.Editor): Draft? = editorBaseline.takeIf { pages.value.last() == editor }

    fun save(editor: Screen.Editor, draft: Draft) = dispatch {
        if (pages.value.last() != editor) return@dispatch
        val at = System.currentTimeMillis()
        val id = editor.id
        if (id == null) repo.addTask(uniqueId(), draft, at, calDav.scope)
        else repo.change { deck ->
            val latest = deck.task(id)?.draft() ?: return@change deck
            val baseline = initialDraft(editor) ?: latest
            deck.edit(id, Draft(
                draft.title.takeUnless { it == baseline.title } ?: latest.title,
                draft.note.takeUnless { it == baseline.note } ?: latest.note,
                if (draft.dueDate == baseline.dueDate) latest.dueDate else draft.dueDate,
                if (draft.estimatedMinutes == baseline.estimatedMinutes) latest.estimatedMinutes else draft.estimatedMinutes,
                draft.energy.takeUnless { it == baseline.energy } ?: latest.energy,
                if (draft.category == baseline.category) latest.category else draft.category,
            ), at)
        }
        pop()
        syncRequests.trySend(Unit)
        message(if (id == null) "新的一件已放入卡片叠" else "这张卡片已更新")
    }

    fun complete(id: String) = dispatch {
        val before = current()
        if (before.task(id)?.let { it.completedAt == null } != true) return@dispatch
        val at = System.currentTimeMillis()
        repo.change { it.complete(id, at, today.value) }
        if (active.value?.base?.taskId == id) active.value = null
        pages.value = pages.value.dropLastWhile {
            (it is Screen.Focus && it.id == id) || (it is Screen.Detail && it.id == id)
        }
        events.trySend(Feedback.Completed(Completion(id, at), before.preferences.ritual))
        syncRequests.trySend(Unit)
    }

    fun restore(id: String, undo: Completion? = null) = dispatch {
        repo.change { it.restore(id, System.currentTimeMillis(), undo) }
        syncRequests.trySend(Unit)
    }

    fun deleteTask(id: String) = dispatch {
        repo.deleteTask(id)
        if (pages.value.last() == Screen.Detail(id)) pop()
        syncRequests.trySend(Unit)
        message("任务已删除")
    }

    fun preferences(transform: (Preferences) -> Preferences) = change { deck ->
        val preferences = transform(deck.preferences)
        val leavingTodayCards = deck.preferences.sortMode == Sort.today && preferences.sortMode != Sort.today &&
            deck.preferences.homeView == HomeView.cards
        val visibleCard = if (leavingTodayCards) deck.currentCard(deck.cardsFor(today.value)) else null
        deck.copy(currentId = (visibleCard ?: deck.current())?.id, preferences = preferences)
    }

    fun shuffle() = change {
        it.copy(currentId = it.current()?.id, shuffleSeed = Random.nextLong(0, 4_294_967_296L))
    }

    fun addCategory(name: String, color: cn.yixin.core.TagColor, onSaved: () -> Unit) = dispatch {
        repo.change { it.addCategory(Category("category-${uniqueId()}", name.trim(), color)) }
        onSaved()
    }

    fun deleteCategory(id: String) = change { it.deleteCategory(id) }

    fun draw() = dispatch {
        val deck = current()
        val date = today.value
        val ids = withContext(Dispatchers.Default) { deck.draw(Random.Default, date) }
        if (ids.isEmpty()) return@dispatch
        val screen = Screen.Draw(ids, ++deal)
        if (pages.value.last() is Screen.Draw) replaceTop(screen)
        else push(screen)
    }

    fun focus(id: String) = dispatch { enterFocus(id) }

    fun chooseDraw(round: Screen.Draw, id: String, onRejected: () -> Unit) = dispatch {
        if (pages.value.last() != round || id !in round.ids) return@dispatch
        var opened = false
        try {
            opened = enterFocus(id)
        } finally {
            if (!opened) onRejected()
        }
    }

    private suspend fun enterFocus(id: String): Boolean {
        if (!foreground || !current().canSelect(id)) return false
        val now = SystemClock.elapsedRealtime()
        pause(now)
        val deck = repo.change { state ->
            val saved = state.progress.find { it.taskId == id } ?: newProgress(id, state.preferences)
            state.select(id).saveProgress(saved)
        }
        if (!foreground) return false
        val saved = deck.progress.first { it.taskId == id }
        when (pages.value.last()) {
            is Screen.Draw, is Screen.Detail -> replaceTop(Screen.Focus(id))
            else -> push(Screen.Focus(id))
        }
        if (!saved.finished) active.value = RunningFocus(saved, SystemClock.elapsedRealtime())
        return true
    }

    fun toggleTimer(id: String) = dispatch {
        if (!foreground || pages.value.last() != Screen.Focus(id)) return@dispatch
        val now = SystemClock.elapsedRealtime()
        if (active.value != null) pause(now)
        else current().progress.find { it.taskId == id && !it.finished }?.let {
            active.value = RunningFocus(it, now)
        }
    }

    fun restartTimer(id: String) = dispatch {
        if (!foreground || pages.value.last() != Screen.Focus(id)) return@dispatch
        val next = newProgress(id, current().preferences)
        repo.change { it.saveProgress(next) }
        if (foreground && pages.value.last() == Screen.Focus(id)) {
            active.value = RunningFocus(next, SystemClock.elapsedRealtime())
        }
    }

    fun requestCheckpoint(session: RunningFocus) = dispatch {
        if (foreground && active.value === session) checkpoint(SystemClock.elapsedRealtime())
    }

    private suspend fun pause(now: Long) {
        val session = active.value ?: return
        active.value = null
        val saved = session.at(now)
        repo.change { it.saveProgress(saved) }
    }

    private suspend fun checkpoint(now: Long) {
        val session = active.value ?: return
        val saved = session.at(now)
        repo.change { it.saveProgress(saved) }
        if (saved.finished) active.value = null
    }

    fun readBackup(uri: Uri) = dispatch {
        withFileOperation {
            val backup = withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                    val data = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        require(data.size() + read <= maxBackupBytes) { "文件超过 48 MiB，请检查是否为一心备份。" }
                        data.write(buffer, 0, read)
                    }
                    data.toByteArray()
                } ?: throw IllegalArgumentException("无法读取这个文件。")
                decodeBackup(bytes.decodeToString(throwOnInvalidSequence = true))
            }
            val deck = current()
            if (pages.value.last() == Screen.Backups) push(Screen.Review(backup, deck, deck.preview(backup)))
        }
    }

    fun applyBackup(review: Screen.Review, options: ImportOptions) = dispatch {
        if (pages.value.last() != review) return@dispatch
        val deck = current()
        if (deck != review.baseline) {
            replaceTop(Screen.Review(review.backup, deck, deck.preview(review.backup)))
            message("本机数据已有变化，请重新确认预览。")
            return@dispatch
        }
        repo.change { it.merge(review.backup, options) }
        pop()
        message("备份已导入")
    }

    fun exportBackup(uri: Uri? = null) = dispatch {
        withFileOperation {
            val data = active.value?.let { current().saveProgress(it.at(SystemClock.elapsedRealtime())) } ?: current()
            val intent = withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val bytes = encodeBackup(data).encodeToByteArray()
                require(bytes.size <= maxBackupBytes) { "备份超过 48 MiB，无法生成文件。" }
                if (uri != null) {
                    val stream = app.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IllegalArgumentException("无法写入所选位置。")
                    stream.use { it.write(bytes) }
                    null
                } else {
                    val root = File(app.cacheDir, "shared-backups").apply { mkdirs() }
                    val expired = System.currentTimeMillis() - 86_400_000
                    root.listFiles().orEmpty().filter { it.lastModified() < expired }.forEach { it.deleteRecursively() }
                    val directory = File(root, uniqueId()).apply { mkdirs() }
                    val file = File(directory, "一心-${LocalDate.now()}.json").apply { writeBytes(bytes) }
                    val fileUri = FileProvider.getUriForFile(app, "${app.packageName}.backup", file)
                    Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, fileUri)
                        clipData = ClipData.newRawUri("一心备份", fileUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
            if (intent == null) message("备份已保存") else events.trySend(Feedback.Share(intent))
        }
    }

    private suspend fun withFileOperation(block: suspend () -> Unit) {
        progress.value = true
        try { block() } finally { progress.value = false }
    }

    private fun current(): DeckState = checkNotNull(state.value)
    private fun message(text: String) { events.trySend(Feedback.Message(text)) }
    private fun push(screen: Screen) {
        if (pages.value.last() != screen) pages.value += screen
    }
    private fun replaceTop(screen: Screen) { pages.value = pages.value.dropLast(1) + screen }
    private fun pop() { if (pages.value.size > 1) pages.value = pages.value.dropLast(1) }

    private fun change(transform: (DeckState) -> DeckState) = dispatch { repo.change(transform) }
    private fun dispatch(action: suspend () -> Unit) { actions.trySend(action) }
    private fun uniqueId() = UUID.randomUUID().toString()
}
