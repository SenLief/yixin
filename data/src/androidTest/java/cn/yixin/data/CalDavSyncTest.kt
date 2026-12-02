package cn.yixin.data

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
            migration.runMigrationsAndValidate(name, 2, true, caldavMigration).close()
            RoomDeckRepository(context, name) { "unused" }.use { repo ->
                repo.open()
                assertEquals("existing-deck", repo.state.value?.datasetId)
                assertEquals("已有任务", repo.state.value?.task("existing")?.title)
                assertTrue(repo.syncChange { it to bindings("scope").isEmpty() })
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

    private inner class TestDav {
        private val list = CalDavCollection("https://test.example/dav/projects/1/", "测试项目")
        private var version = 1
        val resources = linkedMapOf<String, Pair<String, String>>()
        var loseNextResponse = false

        fun fields(uid: String) = checkNotNull(CalendarTodo.parse(resources.getValue("$uid.ics").second, at)).fields

        fun replace(uid: String, fields: SyncFields) {
            resources["$uid.ics"] = etag() to CalendarTodo.create(uid, fields, at, at)
        }

        fun engine(repo: RoomDeckRepository): CalDavSync {
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.pathSegments.last()
                val existing = resources[path]
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Status")
                var body = ""
                val code = when (request.method) {
                    "REPORT" -> {
                        body = "<D:multistatus xmlns:D=\"DAV:\" xmlns:C=\"urn:ietf:params:xml:ns:caldav\">" +
                            resources.entries.joinToString("") { (name, value) ->
                                """<D:response><D:href>/dav/projects/1/$name</D:href><D:propstat>
                                    <D:prop><D:getetag>${value.first}</D:getetag><C:calendar-data><![CDATA[${value.second}]]></C:calendar-data></D:prop>
                                    <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""
                            } + "</D:multistatus>"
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
            return CalDavSync(repo, client, list, "scope") { at }
        }

        private fun etag() = "\"v${version++}\""
    }
}
