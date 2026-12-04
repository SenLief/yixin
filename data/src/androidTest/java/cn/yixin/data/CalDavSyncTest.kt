package cn.yixin.data

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.yixin.core.Draft
import cn.yixin.core.complete
import cn.yixin.core.edit
import cn.yixin.core.restore
import cn.yixin.core.togglePin
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalDavSyncTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val at = 1_796_169_600_000L

    @get:Rule val migration = MigrationTestHelper(instrumentation, YixinDatabase::class.java)

    @Test fun upgradesExistingDeckWithoutChangingItsData() = runBlocking {
        val name = "${UUID.randomUUID()}.db"
        try {
            migration.createDatabase(name, 1).use { db ->
                db.execSQL("INSERT INTO tasks VALUES ('existing','已有任务','',NULL,NULL,'medium',NULL,1,1,NULL)")
                db.execSQL("INSERT INTO manual_order VALUES ('existing',0)")
                db.execSQL("INSERT INTO device_state VALUES (0,'existing-deck','existing',NULL,1,'sage','manual','stamp','cards','countdown',25,'quiet',0)")
            }
            migration.runMigrationsAndValidate(name, 2, true, caldavMigration).use { db ->
                db.execSQL("INSERT INTO caldav_tasks (taskId, scope, uid, deleting) VALUES ('existing', 'scope', 'pending', 0)")
            }
            migration.runMigrationsAndValidate(name, 3, true, caldavCursorMigration).close()
            RoomDeckRepository(context, name) { "unused" }.use { repo ->
                repo.open()
                assertEquals("existing-deck", repo.state.value?.datasetId)
                assertEquals("已有任务", repo.state.value?.task("existing")?.title)
                val snapshot = repo.syncSnapshot("scope").metadata
                assertEquals("pending", snapshot.bindings.single().uid)
                assertNull(snapshot.cursor)
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test fun retriesCreationAfterRestartAndSyncsCompleteRestoreAndDelete() = runBlocking {
        val name = "${UUID.randomUUID()}.db"
        val server = TestDav()
        try {
            RoomDeckRepository(context, name) { "dataset" }.use { repo ->
                repo.open()
                repo.addTask("local-only", Draft("仅在本机"), at, null)
                repo.addTask("remote-new", Draft("连接后新建", note = "备注"), at, "scope")
                server.loseNextResponse = true
                assertTrue(runCatching { server.engine(repo).run() }.exceptionOrNull() is IOException)
                assertEquals(1, server.resources.size)
                repo.change { it.edit("remote-new", Draft("断线时编辑", note = "备注"), at + 10) }
            }
            RoomDeckRepository(context, name) { "unused" }.use { repo ->
                repo.open()
                val sync = server.engine(repo)
                assertTrue(sync.run().conflicts.isEmpty())
                assertEquals(1, server.resources.size)
                assertEquals("断线时编辑", server.fields("remote-new").title)
                repo.change { it.complete("remote-new", at + 1_000) }
                sync.run()
                assertNotNull(server.fields("remote-new").completed)
                repo.change { it.restore("remote-new", at + 2_000) }
                sync.run()
                assertNull(server.fields("remote-new").completed)
                repo.deleteTask("remote-new")
                sync.run()
                assertTrue(server.resources.isEmpty())
                assertNull(repo.state.value?.task("remote-new"))
                assertEquals("仅在本机", repo.state.value?.task("local-only")?.title)
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test fun mergesIndependentEditsAndLetsUserKeepEitherConflictingValue() = runBlocking {
        val name = "${UUID.randomUUID()}.db"
        val server = TestDav()
        try {
            RoomDeckRepository(context, name) { "dataset" }.use { repo ->
                repo.open()
                val sync = server.engine(repo)
                server.replace("from-server", SyncFields("原始标题", "原始备注", null, null))
                sync.run()
                val id = checkNotNull(repo.state.value).tasks.single().id
                repo.change { it.edit(id, checkNotNull(it.task(id)).draft().copy(title = "本机标题"), at + 10).togglePin(id) }
                server.replace("from-server", server.fields("from-server").copy(note = "远端备注"))
                assertTrue(sync.run().conflicts.isEmpty())
                assertEquals("本机标题", server.fields("from-server").title)
                assertEquals("远端备注", repo.state.value?.task(id)?.note)
                repo.change { it.edit(id, checkNotNull(it.task(id)).draft().copy(title = "本机之后改的标题"), at + 20) }
                server.replace("from-server", server.fields("from-server").copy(title = "远端之后改的标题"))
                val conflict = sync.run().conflicts.single()
                assertEquals(ConflictKind.fields, conflict.kind)
                assertEquals("本机之后改的标题", repo.state.value?.task(id)?.title)
                sync.resolve(conflict, useLocal = false)
                assertEquals("远端之后改的标题", repo.state.value?.task(id)?.title)
                server.replace("from-server", server.fields("from-server").copy(completed = at + 1000))
                sync.run()
                assertNotNull(repo.state.value?.task(id)?.completedAt)
                assertNull(repo.state.value?.pinnedId)
                server.resources.clear()
                sync.run()
                assertNull(repo.state.value?.task(id))
                assertTrue(checkNotNull(repo.state.value).manualOrder.isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test fun keepsCursorAcrossRestartAndWritesChangesWithAnEmptyDelta() = runBlocking {
        val name = "${UUID.randomUUID()}.db"
        val server = TestDav(supportsDelta = true)
        server.replace("one", SyncFields("第一项", "", null, null))
        server.replace("two", SyncFields("第二项", "", null, null))
        try {
            RoomDeckRepository(context, name) { "dataset" }.use { repo ->
                repo.open()
                server.engine(repo).run()
                assertNotNull(repo.syncSnapshot("scope").metadata.cursor?.token)
            }
            val statements = ConcurrentLinkedQueue<String>()
            val database = Room.databaseBuilder(context, YixinDatabase::class.java, name)
                .setQueryCallback(Dispatchers.Unconfined, object : RoomDatabase.QueryCallback {
                    override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                        statements.add(sqlQuery)
                    }
                })
                .build()
            RoomDeckRepository(database) { "unused" }.use { repo ->
                repo.open()
                val sync = server.engine(repo)
                server.requests.clear()
                statements.clear()
                sync.run()
                assertEquals(listOf("sync-collection"), server.requests)
                assertEquals(1, statements.count { "FROM caldav_tasks" in it })
                assertEquals(1, statements.count { "FROM caldav_cursors" in it })
                assertTrue(statements.none { it.startsWith("BEGIN") })
                assertEquals(2, repo.state.value?.tasks?.size)

                statements.clear()
                sync.run()
                assertTrue(statements.isEmpty())

                // Reconcile an empty report after the local deck changes in flight.
                server.beforeReport = {
                    repo.change { it.copy(shuffleSeed = it.shuffleSeed + 1) }
                    statements.clear()
                }
                sync.run()
                assertTrue("No-op reconciliation ran SQL: $statements", statements.isEmpty())

                server.replace("one", server.fields("one").copy(completed = at + 1_000))
                server.requests.clear()
                statements.clear()
                sync.run()
                assertEquals(listOf("sync-collection", "GET one.ics"), server.requests)
                assertTrue(statements.none { "FROM caldav_tasks" in it || "FROM caldav_cursors" in it })
                val one = checkNotNull(repo.state.value).tasks.first { it.title == "第一项" }
                assertNotNull(one.completedAt)

                repo.change { it.restore(one.id, at + 2_000) }
                sync.run()
                assertNull(server.fields("one").completed)

                server.resources.remove("two.ics")
                sync.run()
                assertEquals(listOf(one.id), repo.state.value?.tasks?.map { it.id })

                server.beforeReport = { repo.addTask("new", Draft("增量检查期间新建", dueDate = "2026-12-03"), at, "scope") }
                sync.run()
                assertEquals("增量检查期间新建", server.fields("new").title)
                assertTrue(server.resources.getValue("new.ics").second.contains("DUE;VALUE=DATE:20261203"))

                val metadata = repo.syncSnapshot("scope").metadata
                repo.addTask("offline", Draft("仅存本机"), at, null)
                statements.clear()
                assertTrue(repo.syncSnapshot("scope").metadata === metadata)
                assertTrue(statements.isEmpty())

                repo.deleteTask("offline")
                assertNull(repo.state.value?.task("offline"))
                statements.clear()
                repo.deleteTask("offline")
                assertTrue(repo.syncSnapshot("scope").metadata === metadata)
                assertTrue(statements.single().contains("FROM caldav_tasks"))

                statements.clear()
                repo.deleteTask("new")
                val bindingUpdates = statements.filter { it.startsWith("UPDATE") && "caldav_tasks" in it }
                assertEquals(1, bindingUpdates.size)
                assertTrue(statements.none { it.startsWith("INSERT") && "caldav_tasks" in it })
                val deleting = repo.syncSnapshot("scope").metadata
                assertTrue(deleting.bindings.single { it.taskId == "new" }.deleting)

                statements.clear()
                repo.deleteTask("new")
                assertTrue(repo.syncSnapshot("scope").metadata === deleting)
                assertTrue(statements.single().contains("FROM caldav_tasks"))
                sync.run()
                assertTrue("new.ics" !in server.resources)
                val beforeFullCheck = repo.syncSnapshot("scope").metadata
                assertTrue(beforeFullCheck.bindings.none { it.taskId == "new" })

                statements.clear()
                val checkedAt = at + 60_000
                server.engine(repo, checkedAt).run(forceFull = true)
                val afterFullCheck = repo.syncSnapshot("scope").metadata
                assertEquals(checkedAt, afterFullCheck.cursor?.checkedAt)
                assertTrue(beforeFullCheck.bindings === afterFullCheck.bindings)
                assertTrue("Expected a cursor write: $statements", statements.any { "caldav_cursors" in it })
                assertTrue("Unexpected metadata reads: $statements",
                    statements.none { "FROM caldav_tasks" in it || "FROM caldav_cursors" in it })
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test fun recoversExpiredTokensAndFallsBackWhenAReportOmitsDeletions() = runBlocking {
        val name = "${UUID.randomUUID()}.db"
        val server = TestDav(supportsDelta = true)
        server.replace("one", SyncFields("第一项", "", null, null))
        server.replace("two", SyncFields("第二项", "", null, null))
        try {
            RoomDeckRepository(context, name) { "dataset" }.use { repo ->
                repo.open()
                val sync = server.engine(repo)
                sync.run()

                server.expireTokens()
                server.replace("one", server.fields("one").copy(title = "远端改动"))
                server.requests.clear()
                sync.run()
                assertEquals(listOf("sync-collection", "sync-collection", "GET one.ics"), server.requests)
                assertTrue(checkNotNull(repo.state.value).tasks.any { it.title == "远端改动" })

                server.repeatsSnapshots = true
                server.resources.remove("two.ics")
                server.requests.clear()
                sync.run()
                assertEquals(listOf("sync-collection", "calendar-query", "GET two.ics"), server.requests)
                assertNull(repo.syncSnapshot("scope").metadata.cursor?.token)
                assertEquals(listOf("远端改动"), repo.state.value?.tasks?.map { it.title })
                server.requests.clear()
                sync.run()
                assertEquals(listOf("calendar-query"), server.requests)

                server.replace("one", server.fields("one").copy(title = "版本变了"))
                server.requests.clear()
                sync.run()
                assertEquals(listOf("calendar-query", "GET one.ics"), server.requests)
                assertTrue(checkNotNull(repo.state.value).tasks.any { it.title == "版本变了" })
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    private inner class TestDav(private val supportsDelta: Boolean = false) {
        private val pathPrefix = "/dav/calendars/tasks/"
        private val list = CalDavCollection("https://test.example$pathPrefix", "测试待办")
        private var version = 1
        private var revision = 1
        private val snapshots = linkedMapOf<String, Map<String, String>>()
        val resources = linkedMapOf<String, Pair<String, String>>()
        val requests = mutableListOf<String>()
        var loseNextResponse = false
        var repeatsSnapshots = false
        var beforeReport: (suspend () -> Unit)? = null

        fun expireTokens() = snapshots.clear()

        fun fields(uid: String) = checkNotNull(CalendarTodo.parse(resources.getValue("$uid.ics").second, at)).fields

        fun replace(uid: String, fields: SyncFields) {
            resources["$uid.ics"] = etag() to CalendarTodo.create(uid, fields, at, at)
        }

        fun engine(repo: RoomDeckRepository, now: Long = at): CalDavSync {
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.pathSegments.last()
                val existing = resources[path]
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Status")
                if (request.method != "REPORT") requests.add("${request.method} $path")
                var body = ""
                val code = when (request.method) {
                    "REPORT" -> {
                        beforeReport?.let { action ->
                            beforeReport = null
                            runBlocking { action() }
                        }
                        val query = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                        val isDelta = "<D:sync-collection" in query
                        requests.add(if (isDelta) "sync-collection" else "calendar-query")
                        if (isDelta && !supportsDelta) {
                            return@addInterceptor response.code(405).body("".toResponseBody()).build()
                        }
                        val priorToken = Regex("<D:sync-token>(.*?)</D:sync-token>").find(query)
                            ?.groupValues?.get(1)?.takeIf(String::isNotEmpty)
                        if (priorToken != null && priorToken !in snapshots) {
                            return@addInterceptor response.code(403).body("".toResponseBody()).build()
                        }
                        val previous = if (repeatsSnapshots) emptyMap() else snapshots[priorToken].orEmpty()
                        val current = resources.mapValues { it.value.first }
                        val token = if (isDelta) {
                            priorToken?.takeIf { repeatsSnapshots }
                                ?: snapshots.entries.lastOrNull()?.takeIf { it.value == current }?.key
                                ?: "urn:test:${revision++}".also { snapshots[it] = current }
                        } else null
                        body = report(query, previous, token)
                        207
                    }
                    "GET" -> if (existing == null) 404 else {
                        response.header("ETag", existing.first)
                        body = existing.second
                        200
                    }
                    "PUT" -> if (existing != null && request.header("If-Match") != existing.first) 412 else {
                        if (existing == null) assertEquals("*", request.header("If-None-Match"))
                        val data = Buffer()
                        request.body!!.writeTo(data)
                        resources[path] = etag() to data.readUtf8()
                        if (loseNextResponse) {
                            loseNextResponse = false
                            throw IOException("Simulated response loss after commit")
                        }
                        if (existing == null) 201 else 204
                    }
                    "DELETE" -> if (existing == null) 404 else {
                        assertEquals(existing.first, request.header("If-Match"))
                        resources.remove(path)
                        204
                    }
                    else -> error("Unknown method ${request.method}")
                }
                response.code(code).body(body.toResponseBody()).build()
            }.build()
            val client = CalDavClient(CalDavClient.credentials(list.url, "tester", "secret"), http)
            return CalDavSync(repo, client, list, "scope") { now }
        }

        private fun report(query: String, previous: Map<String, String>, token: String?) = buildString {
            append("""<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">""")
            for ((name, value) in resources) {
                if (previous[name] == value.first) continue
                val data = if ("<C:calendar-data/>" in query) "<C:calendar-data><![CDATA[${value.second}]]></C:calendar-data>" else ""
                append("""<D:response><D:href>$pathPrefix$name</D:href><D:propstat>
                    <D:prop><D:getetag>${value.first}</D:getetag>$data</D:prop>
                    <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""")
            }
            for (name in previous.keys - resources.keys) {
                append("""<D:response><D:href>$pathPrefix$name</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>""")
            }
            if (token != null) append("<D:sync-token>$token</D:sync-token>")
            append("</D:multistatus>")
        }

        private fun etag() = "\"v${version++}\""
    }
}
