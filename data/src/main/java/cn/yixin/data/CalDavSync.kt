package cn.yixin.data

import cn.yixin.core.DeckState
import cn.yixin.core.Energy
import cn.yixin.core.Task
import cn.yixin.core.complete
import cn.yixin.core.restore
import java.util.UUID
import kotlinx.coroutines.CancellationException

enum class ConflictKind { fields, removedRemotely, removedLocally, uncertainCompletion }

class CalDavConflict internal constructor(
    val taskId: String,
    val title: String,
    val kind: ConflictKind,
    val differences: List<CalDavField>,
    internal val expected: CalDavBinding,
    internal val remote: RemoteTodo?,
) {
    fun serverValue(field: CalDavField): String? = when (field) {
        CalDavField.title -> remote?.todo?.fields?.title
        CalDavField.note -> remote?.todo?.fields?.note
        CalDavField.due -> remote?.todo?.fields?.due
    }
}

internal data class SyncResult(val conflicts: List<CalDavConflict>, val issue: String?)

private data class SyncWork(val row: CalDavBinding, val local: Task?, val remote: RemoteTodo?)
private data class SyncPlan(val work: List<SyncWork>, val conflicts: List<CalDavConflict>)

internal class CalDavSync(
    private val repo: RoomDeckRepository,
    private val client: CalDavClient,
    private val collection: CalDavCollection,
    private val scope: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(): SyncResult {
        val now = clock()
        val listing = client.list(collection.url, now)
        val tasks = listing.tasks.toMutableMap()
        val confirmedRemoved = mutableSetOf<String>()
        // A successful REPORT can still omit a task on some servers. Verify its last known URI.
        if (listing.skipped == 0) {
            for (binding in repo.bindingLocations(scope)) {
                if (binding.uid in tasks) continue
                val entry = client.fetch(collection.url, binding.href, now)
                if (entry?.todo?.uid == binding.uid) tasks[binding.uid] = entry
                else confirmedRemoved.add(binding.uid)
            }
        }
        val plan = reconcile(tasks, confirmedRemoved, now)
        var issue = if (listing.skipped == 0) null else "有 ${listing.skipped} 项服务端数据无法确认，已保留相关本机任务。"
        for (item in plan.work) {
            try {
                upload(item)
            } catch (error: DavFailure) {
                if (error.status in listOf(401, 429) || error.status >= 500) throw error
                if (issue == null) issue = error.message
            }
        }
        return SyncResult(plan.conflicts, issue)
    }

    private suspend fun reconcile(tasks: Map<String, RemoteTodo>, missing: Set<String>, now: Long): SyncPlan =
        repo.syncChange { deck ->
            var next = deck
            val bindings = bindings(scope)
            val work = mutableListOf<SyncWork>()
            val conflicts = mutableListOf<CalDavConflict>()
            val updates = mutableListOf<CalDavBinding>()
            val removals = mutableListOf<String>()
            val boundUids = bindings.mapTo(hashSetOf()) { it.uid }
            val localTasks = deck.tasks.associateBy(Task::id)
            for (initial in bindings) {
                val remote = tasks[initial.uid]
                var local = localTasks[initial.taskId]
                if (remote == null) {
                    if (initial.base == null && !initial.deleting && local != null) {
                        work.add(SyncWork(initial, local, null))
                    } else if (initial.uid in missing) {
                        if (initial.deleting || local == null || local.syncFields().sameAs(checkNotNull(initial.base))) {
                            next = next.withoutTask(initial.taskId)
                            removals.add(initial.taskId)
                        } else conflicts.add(conflict(initial, local, null, ConflictKind.removedRemotely))
                    }
                    continue
                }

                // A request may have committed before the connection dropped. The saved payload
                // disambiguates it from a new remote edit and keeps subsequent local edits pending.
                val submitted = initial.sent?.takeIf { remote.todo.fields.matchesSent(it, remote.todo.vikunja) }
                val row = if (submitted != null) initial.committed(remote) else initial
                if (submitted != null && local != null) {
                    val latest = mergeFields(submitted, local.syncFields(), remote.todo.fields, preferLocal = true).fields
                    next = next.applyFields(local.id, latest, now)
                    local = next.task(local.id)
                }
                val base = row.base
                if (row.deleting) {
                    val remoteChanged = base == null || !base.sameAs(remote.todo.fields) ||
                        (row.etag != null && remote.etag != null && row.etag != remote.etag)
                    if (remoteChanged) conflicts.add(conflict(initial, null, remote, ConflictKind.removedLocally))
                    else {
                        row.committed(remote).takeUnless { it == initial }?.let(updates::add)
                        work.add(SyncWork(row, null, remote))
                    }
                    continue
                }
                if (local == null) {
                    // A backup can have different local IDs. Don't send a delete on its behalf.
                    next = next.importRemote(row.taskId, remote, now)
                    row.committed(remote).takeUnless { it == initial }?.let(updates::add)
                    continue
                }
                val localFields = local.syncFields()
                if (remote.todo.vikunja && remote.todo.recurring && base != null && base.completed == null &&
                    row.sent?.completed != null && remote.todo.fields.completed == null && localFields.completed != null
                ) {
                    conflicts.add(conflict(initial, local, remote, ConflictKind.uncertainCompletion))
                    continue
                }
                val merged = if (base != null) mergeFields(base, localFields, remote.todo.fields)
                else MergeFields(localFields, CalDavField.entries)
                if (merged.conflicts.isNotEmpty()) {
                    conflicts.add(conflict(initial, local, remote, ConflictKind.fields, merged.conflicts))
                    continue
                }
                next = next.applyFields(local.id, merged.fields, now)
                row.committed(remote).takeUnless { it == initial }?.let(updates::add)
                if (!merged.fields.sameAs(remote.todo.fields)) work.add(SyncWork(row, next.task(local.id), remote))
            }
            val imports = tasks.filterKeys { it !in boundUids }.map { (uid, remote) ->
                val id = UUID.randomUUID().toString()
                updates.add(CalDavBinding(id, scope, uid).committed(remote))
                remote.toTask(id, now)
            }
            next = next.withImportedTasks(imports)
            if (updates.isNotEmpty()) putBindings(updates)
            removals.chunked(SQLITE_BATCH_SIZE).forEach { removeBindings(it) }
            next to SyncPlan(work, conflicts)
        }

    private suspend fun upload(item: SyncWork) {
        val (row, local, listed) = item
        val now = clock()
        val desired = local?.syncFields()
        val remote = listed?.let {
            // Vikunja versions tasks by seconds. Verify the latest fields even when the tag matches.
            if (it.etag != null && !it.todo.vikunja) it
            else client.fetch(collection.url, it.url, now)?.takeIf { fresh ->
                fresh.todo.uid == row.uid && fresh.todo.fields.sameAs(it.todo.fields) &&
                    (it.etag == null || it.etag == fresh.etag) &&
                    (local != null || it.todo.sameDocumentAs(fresh.todo))
            } ?: throw changedOnServer()
        }
        val href = remote?.url ?: CalDavClient.newResource(collection.url, row.uid)
        val etag = remote?.etag
        if (remote != null && etag == null) throw DavFailure(0, "服务端未提供任务版本号，待上传的修改已保留。")
        if (!stage(row.taskId, href, desired)) return

        if (desired == null) {
            val status = client.delete(collection.url, href, checkNotNull(etag))
            if (status in listOf(409, 412)) throw changedOnServer()
            repo.syncChange { deck ->
                if (binding(row.taskId)?.deleting == true) removeBindings(listOf(row.taskId))
                deck to Unit
            }
            return
        }

        val vikunja = Regex("/dav/projects/-?[0-9]+/?$").containsMatchIn(collection.url)
        val content = remote?.todo?.update(desired, now) ?: CalendarTodo.create(row.uid, desired, checkNotNull(local).createdAt, now, vikunja)
        val status = client.put(collection.url, href, etag, content)
        if (status in listOf(404, 409, 412)) {
            repo.syncChange { deck ->
                binding(row.taskId)?.takeUnless { it.deleting }?.let { putBinding(it.copy(sent = null)) }
                deck to Unit
            }
            throw changedOnServer()
        }
        val saved = client.fetch(collection.url, href, clock())?.takeIf { it.todo.uid == row.uid }
            ?: throw DavFailure(0, "暂时无法确认服务端已保存任务，下次会重新核对。")
        val actual = saved.todo.fields
        val advancedRecurrence = remote?.todo?.vikunja == true && remote.todo.recurring && remote.todo.fields.completed == null &&
            desired.completed != null && actual.completed == null &&
            actual.title == desired.title && notesMatch(actual.note, desired.note, saved.todo.vikunja)
        if (!advancedRecurrence && !actual.matchesSent(desired, saved.todo.vikunja)) {
            throw DavFailure(0, "服务端返回的任务与提交内容不一致，已保留本机修改。")
        }
        repo.syncChange { deck ->
            val binding = binding(row.taskId) ?: return@syncChange (deck to Unit)
            val latest = deck.task(row.taskId)
            val updated = if (latest == null) deck else {
                val rebased = mergeFields(desired, latest.syncFields(), actual, preferLocal = true).fields
                deck.applyFields(row.taskId, rebased, clock())
            }
            putBinding(binding.committed(saved))
            updated to Unit
        }
    }

    private suspend fun stage(id: String, href: String, desired: SyncFields?): Boolean =
        repo.syncChange { deck ->
            val row = binding(id) ?: return@syncChange (deck to false)
            val latest = deck.task(id)
            val current = if (desired == null) row.deleting else !row.deleting && latest?.syncFields()?.sameAs(desired) == true
            if (current) putBinding(row.copy(href = href, sent = desired))
            deck to current
        }

    suspend fun resolve(conflict: CalDavConflict, useLocal: Boolean) {
        repo.syncChange { deck ->
            val id = conflict.taskId
            val row = binding(id) ?: return@syncChange (deck to Unit)
            if (row != conflict.expected || row.scope != scope) return@syncChange (deck to Unit)
            val remote = conflict.remote
            val local = deck.task(id)
            val now = clock()
            val next = when (conflict.kind) {
                ConflictKind.removedRemotely -> {
                    if (!useLocal) {
                        removeBindings(listOf(id))
                        deck.withoutTask(id)
                    } else {
                        putBinding(CalDavBinding(id, scope, UUID.randomUUID().toString()))
                        deck
                    }
                }
                ConflictKind.removedLocally -> {
                    val saved = checkNotNull(remote)
                    putBinding(row.committed(saved).copy(deleting = useLocal))
                    if (useLocal) deck else deck.importRemote(id, saved, now)
                }
                ConflictKind.fields, ConflictKind.uncertainCompletion -> {
                    val saved = checkNotNull(remote)
                    val here = checkNotNull(local).syncFields()
                    val fields = row.base?.let { mergeFields(it, here, saved.todo.fields, useLocal).fields }
                        ?: if (useLocal) here else saved.todo.fields
                    val resolved = if (conflict.kind == ConflictKind.uncertainCompletion && !useLocal) {
                        fields.copy(completed = saved.todo.fields.completed)
                    } else fields
                    putBinding(row.committed(saved))
                    deck.applyFields(id, resolved, now)
                }
            }
            next to Unit
        }
    }
}

private fun changedOnServer() = DavFailure(0, "服务端任务刚刚发生变化，下次同步会重新核对。")

private fun SyncFields.matchesSent(sent: SyncFields, vikunja: Boolean) =
    copy(note = if (notesMatch(note, sent.note, vikunja)) sent.note else note).sameAs(sent)

private val noteWhitespace = Regex("\\s+")

private fun notesMatch(a: String, b: String, vikunja: Boolean): Boolean =
    if (vikunja) a.trim().replace(noteWhitespace, " ") == b.trim().replace(noteWhitespace, " ")
    else a.replace("\r\n", "\n") == b.replace("\r\n", "\n")

private fun CalDavBinding.committed(remote: RemoteTodo) = copy(
    href = remote.url, etag = remote.etag, base = remote.todo.fields, sent = null,
)

private fun conflict(
    row: CalDavBinding, local: Task?, remote: RemoteTodo?, kind: ConflictKind, fields: List<CalDavField> = emptyList(),
): CalDavConflict = CalDavConflict(
    row.taskId, local?.title ?: remote?.todo?.fields?.title ?: row.base?.title ?: "待办",
    kind, fields, row, remote,
)

private fun DeckState.importRemote(id: String, remote: RemoteTodo, now: Long) = withImportedTasks(listOf(remote.toTask(id, now)))

private fun DeckState.withImportedTasks(imports: List<Task>): DeckState {
    if (imports.isEmpty()) return this
    return copy(tasks = tasks + imports, manualOrder = manualOrder + imports.map(Task::id),
        currentId = currentId ?: imports.firstOrNull { it.completedAt == null }?.id)
}

private fun RemoteTodo.toTask(id: String, now: Long): Task {
    val fields = todo.fields
    val created = todo.created ?: todo.modified ?: now
    return Task(
        id, fields.title, fields.note, fields.due, null, Energy.medium, null,
        created, maxOf(created, todo.modified ?: created), fields.completed,
    )
}

private fun DeckState.applyFields(id: String, fields: SyncFields, now: Long): DeckState {
    val previous = task(id) ?: return this
    if (previous.syncFields().sameAs(fields)) return this
    val transitioned = when {
        previous.completedAt == null && fields.completed != null -> complete(id, fields.completed)
        previous.completedAt != null && fields.completed == null -> restore(id, now)
        else -> this
    }
    return transitioned.copy(tasks = transitioned.tasks.map {
        if (it.id == id) it.copy(title = fields.title, note = fields.note, dueDate = fields.due, updatedAt = maxOf(it.updatedAt, now))
        else it
    })
}
