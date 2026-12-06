package cn.yixin.data

import cn.yixin.core.DeckState
import cn.yixin.core.Energy
import cn.yixin.core.Task
import cn.yixin.core.complete
import cn.yixin.core.restore
import java.util.UUID

enum class ConflictKind { fields, removedRemotely, removedLocally, uncertainCompletion }

enum class CalDavConflictPolicy(val label: String) {
    manual("手动处理"),
    local("以本机为最新"),
    server("以服务端为最新"),
}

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
private const val FULL_CHECK_INTERVAL_MS = 15 * 60_000L

internal class CalDavSync(
    private val repo: RoomDeckRepository,
    private val client: CalDavClient,
    private val collection: CalDavCollection,
    private val scope: String,
    private val policy: CalDavConflictPolicy = CalDavConflictPolicy.manual,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(forceFull: Boolean = false): SyncResult {
        val now = clock()
        val (deck, metadata) = repo.syncSnapshot(scope)
        val cursor = metadata.cursor
        // Periodically reread contents because some servers use second-resolution ETags.
        val fullCheck = forceFull || cursor == null || now < cursor.checkedAt || now - cursor.checkedAt >= FULL_CHECK_INTERVAL_MS
        val token = cursor?.token.takeUnless { fullCheck }
        val localTasks = deck.tasks.associateBy(Task::id)
        val pending = hashSetOf<String>()
        val knownEtags = mutableMapOf<String, String>()
        var hasPendingCreate = false
        for (row in metadata.bindings) {
            val local = localTasks[row.taskId]
            if (row.base == null && !row.deleting && local != null) hasPendingCreate = true
            if (row.sent != null || row.deleting || row.base == null || local == null || !local.syncFields().sameAs(row.base)) {
                pending.add(row.taskId)
            } else if (row.href != null && row.etag != null) {
                knownEtags[row.href] = row.etag
            }
        }

        val changes = token?.let { client.changes(collection.url, it, now, knownEtags) }
        // Some servers return all live resources for an unchanged token, without deletion entries.
        val repeatsSnapshot = changes?.let { it.token == token && it.hasEntries } == true
        val delta = changes.takeUnless { repeatsSnapshot }
        val listing = delta ?: run {
            val etags = knownEtags.takeUnless { fullCheck }
            val fresh = if (fullCheck || (token != null && !repeatsSnapshot)) {
                client.changes(collection.url, null, now, etags.orEmpty(), includeData = fullCheck)
            } else null
            // A server that rejects and then reissues the same token cannot use it for this interval.
            fresh?.let { it.copy(token = it.token.takeUnless { value -> value == token }) }
                ?: client.list(collection.url, now, etags)
        }
        val tasks = listing.tasks.toMutableMap()
        val confirmedRemoved = mutableSetOf<String>()
        var skipped = listing.skipped
        for (binding in metadata.bindings) {
            val href = binding.href ?: continue
            if (binding.uid in tasks || href in listing.unchanged) continue
            if (href in listing.otherComponents) {
                skipped++
                continue
            }
            // A snapshot may omit an existing task. A delta may omit a locally edited task.
            if (delta == null || href in listing.removed || binding.taskId in pending) {
                try {
                    val entry = client.fetch(collection.url, href, now)
                    if (entry?.todo?.uid == binding.uid) tasks[binding.uid] = entry
                    else confirmedRemoved.add(binding.uid)
                } catch (error: DavFailure) {
                    if (error.status != 0) throw error
                    skipped++
                }
            }
        }
        var issue = if (skipped == 0) null else "有 ${skipped} 项服务端数据无法确认，已保留相关本机任务。"
        val missing = if (skipped == 0) confirmedRemoved else emptySet()
        val nextCursor = if (skipped == 0) {
            CalDavCursor(scope, listing.token, if (fullCheck) now else checkNotNull(cursor).checkedAt)
                .takeUnless { it == cursor }
        } else null
        if (tasks.isEmpty() && missing.isEmpty() && nextCursor == null && !hasPendingCreate &&
            repo.state.value === deck
        ) return SyncResult(emptyList(), issue)

        val plan = reconcile(tasks, missing, now, nextCursor)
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

    private suspend fun reconcile(
        tasks: Map<String, RemoteTodo>,
        missing: Set<String>,
        now: Long,
        cursor: CalDavCursor?,
    ): SyncPlan =
        repo.reconcileSync(scope) { deck, bindings ->
            var next = deck
            val work = mutableListOf<SyncWork>()
            val conflicts = mutableListOf<CalDavConflict>()
            val updates = mutableListOf<CalDavBinding>()
            val removals = mutableListOf<String>()
            val boundUids = bindings.mapTo(hashSetOf()) { it.uid }
            val localTasks = deck.tasks.associateBy(Task::id)
            val preferLocal = when (policy) {
                CalDavConflictPolicy.manual -> null
                CalDavConflictPolicy.local -> true
                CalDavConflictPolicy.server -> false
            }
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
                        } else if (preferLocal == null) {
                            conflicts.add(conflict(initial, local, null, ConflictKind.removedRemotely))
                        } else {
                            next = resolveConflict(
                                next, initial, initial, local, null, ConflictKind.removedRemotely,
                                preferLocal, now, updates, removals, work,
                            )
                        }
                    }
                    continue
                }

                // A request may have committed before the connection dropped. The saved payload
                // disambiguates it from a new remote edit and keeps subsequent local edits pending.
                val submitted = initial.sent?.takeIf { remote.todo.fields.matchesSent(it, remote.todo.vikunja) }
                val row = if (submitted != null) initial.committed(remote) else initial
                if (submitted != null && local != null) {
                    val latest = mergeFields(submitted, local.syncFields(), remote.todo.fields, preferLocal = true).fields
                    next = next.applyFields(local, latest, now)
                    local = next.task(local.id)
                }
                val base = row.base
                if (row.deleting) {
                    val remoteChanged = base == null || !base.sameAs(remote.todo.fields) ||
                        (row.etag != null && remote.etag != null && row.etag != remote.etag)
                    if (remoteChanged) {
                        if (preferLocal == null) conflicts.add(conflict(initial, null, remote, ConflictKind.removedLocally))
                        else next = resolveConflict(
                            next, initial, row, null, remote, ConflictKind.removedLocally,
                            preferLocal, now, updates, removals, work,
                        )
                    } else {
                        val committed = row.committed(remote)
                        committed.takeUnless { it == initial }?.let(updates::add)
                        work.add(SyncWork(committed, null, remote))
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
                    if (preferLocal == null) conflicts.add(conflict(initial, local, remote, ConflictKind.uncertainCompletion))
                    else next = resolveConflict(
                        next, initial, row, local, remote, ConflictKind.uncertainCompletion,
                        preferLocal, now, updates, removals, work,
                    )
                    continue
                }
                if (preferLocal != null) {
                    next = resolveConflict(
                        next, initial, row, local, remote, ConflictKind.fields,
                        preferLocal, now, updates, removals, work,
                    )
                    continue
                }
                val merged = if (base != null) mergeFields(base, localFields, remote.todo.fields)
                else MergeFields(localFields, CalDavField.entries)
                if (merged.conflicts.isNotEmpty()) {
                    conflicts.add(conflict(initial, local, remote, ConflictKind.fields, merged.conflicts))
                    continue
                }
                next = next.applyFields(local, merged.fields, now)
                val committed = row.committed(remote)
                committed.takeUnless { it == initial }?.let(updates::add)
                if (!merged.fields.sameAs(remote.todo.fields)) work.add(SyncWork(committed, next.task(local.id), remote))
            }
            val imports = tasks.filterKeys { it !in boundUids }.map { (uid, remote) ->
                val id = UUID.randomUUID().toString()
                updates.add(CalDavBinding(id, scope, uid).committed(remote))
                remote.toTask(id, now)
            }
            next = next.withImportedTasks(imports)
            CalDavReconciliation(next, updates, removals, cursor.takeIf { conflicts.isEmpty() }, SyncPlan(work, conflicts))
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
            repo.reconcileSync(scope) { deck, bindings ->
                val removals = if (bindings.any { it.taskId == row.taskId && it.deleting }) listOf(row.taskId) else emptyList()
                CalDavReconciliation(deck, emptyList(), removals, null, Unit)
            }
            return
        }

        val vikunja = Regex("/dav/projects/-?[0-9]+/?$").containsMatchIn(collection.url)
        val content = remote?.todo?.update(desired, now) ?: CalendarTodo.create(row.uid, desired, checkNotNull(local).createdAt, now, vikunja)
        val status = client.put(collection.url, href, etag, content)
        if (status in listOf(404, 409, 412)) {
            repo.reconcileSync(scope) { deck, bindings ->
                val cleared = bindings.find { it.taskId == row.taskId }
                    ?.takeUnless { it.deleting || it.sent == null }
                    ?.let { listOf(it.copy(sent = null)) }
                    .orEmpty()
                CalDavReconciliation(deck, cleared, emptyList(), null, Unit)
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
        repo.reconcileSync(scope) { deck, bindings ->
            val binding = bindings.find { it.taskId == row.taskId }
                ?: return@reconcileSync CalDavReconciliation(deck, emptyList(), emptyList(), null, Unit)
            val latest = deck.task(row.taskId)
            val updated = if (latest == null) deck else {
                val rebased = mergeFields(desired, latest.syncFields(), actual, preferLocal = true).fields
                deck.applyFields(latest, rebased, clock())
            }
            val committed = binding.committed(saved).takeUnless { it == binding }
            CalDavReconciliation(updated, listOfNotNull(committed), emptyList(), null, Unit)
        }
    }

    private suspend fun stage(id: String, href: String, desired: SyncFields?): Boolean =
        repo.reconcileSync(scope) { deck, bindings ->
            val row = bindings.find { it.taskId == id }
                ?: return@reconcileSync CalDavReconciliation(deck, emptyList(), emptyList(), null, false)
            val latest = deck.task(id)
            val current = if (desired == null) row.deleting else !row.deleting && latest?.syncFields()?.sameAs(desired) == true
            val staged = if (current) row.copy(href = href, sent = desired).takeUnless { it == row } else null
            CalDavReconciliation(deck, listOfNotNull(staged), emptyList(), null, current)
        }

    suspend fun resolve(conflict: CalDavConflict, useLocal: Boolean) = resolveAll(listOf(conflict), useLocal)

    suspend fun resolveAll(conflicts: List<CalDavConflict>, useLocal: Boolean) {
        if (conflicts.isEmpty()) return
        repo.reconcileSync(scope) { deck, bindings ->
            var next = deck
            val now = clock()
            val byId = bindings.associateBy(CalDavBinding::taskId)
            val updates = mutableListOf<CalDavBinding>()
            val removals = mutableListOf<String>()
            for (conflict in conflicts) {
                val row = byId[conflict.taskId] ?: continue
                if (row != conflict.expected || row.scope != scope) continue
                next = resolveConflict(
                    next, row, row, next.task(conflict.taskId), conflict.remote, conflict.kind,
                    useLocal, now, updates, removals,
                )
            }
            CalDavReconciliation(next, updates, removals, null, Unit)
        }
    }

    private fun resolveConflict(
        deck: DeckState,
        initial: CalDavBinding,
        row: CalDavBinding,
        local: Task?,
        remote: RemoteTodo?,
        kind: ConflictKind,
        useLocal: Boolean,
        now: Long,
        updates: MutableList<CalDavBinding>,
        removals: MutableList<String>,
        work: MutableList<SyncWork>? = null,
    ): DeckState = when (kind) {
        ConflictKind.removedRemotely -> {
            if (!useLocal) {
                removals.add(row.taskId)
                deck.withoutTask(row.taskId)
            } else {
                val replacement = CalDavBinding(row.taskId, scope, UUID.randomUUID().toString())
                updates.add(replacement)
                if (local != null) work?.add(SyncWork(replacement, local, null))
                deck
            }
        }
        ConflictKind.removedLocally -> {
            val saved = checkNotNull(remote)
            val updated = row.committed(saved).copy(deleting = useLocal)
            updated.takeUnless { it == initial }?.let(updates::add)
            if (useLocal) {
                work?.add(SyncWork(updated, null, saved))
                deck
            } else {
                deck.importRemote(row.taskId, saved, now)
            }
        }
        ConflictKind.fields, ConflictKind.uncertainCompletion -> {
            val saved = checkNotNull(remote)
            if (local == null) deck else {
                val here = local.syncFields()
                val fields = row.base?.let { mergeFields(it, here, saved.todo.fields, useLocal).fields }
                    ?: if (useLocal) here else saved.todo.fields
                val resolved = if (kind == ConflictKind.uncertainCompletion && !useLocal) {
                    fields.copy(completed = saved.todo.fields.completed)
                } else fields
                val next = deck.applyFields(local, resolved, now)
                val committed = row.committed(saved)
                committed.takeUnless { it == initial }?.let(updates::add)
                if (!resolved.sameAs(saved.todo.fields)) work?.add(SyncWork(committed, next.task(local.id), saved))
                next
            }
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

private fun DeckState.applyFields(previous: Task, fields: SyncFields, now: Long): DeckState {
    if (previous.syncFields().sameAs(fields)) return this
    val id = previous.id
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
