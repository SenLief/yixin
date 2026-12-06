package cn.yixin.data

import java.time.Instant
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalDavProtocolTest {
    private val at = Instant.parse("2026-12-02T00:00:00Z").toEpochMilli()
    private val baseline = SyncFields("标题", "备注", "2026-12-02", null)

    @Test fun writesFoldedUnicodeAndRoundTripsCompletionAndRestore() {
        val value = baseline.copy(title = "整理，;\\照片🙂".repeat(20), note = "第一行,;\\\n第二行")
        val raw = CalendarTodo.create("fixed-id", value, at, at)
        assertTrue(raw.split("\r\n").all { it.toByteArray().size <= 75 })
        val first = checkNotNull(CalendarTodo.parse(raw, at))
        assertEquals("fixed-id", first.uid)
        assertEquals(value, first.fields)
        val done = checkNotNull(CalendarTodo.parse(first.update(value.copy(completed = at), at), at))
        assertEquals(at, done.fields.completed)
        val restored = done.update(value, at)
        assertTrue(restored.contains("STATUS:NEEDS-ACTION"))
        assertFalse(restored.contains("COMPLETED:"))
        assertEquals(value, CalendarTodo.parse(restored, at)?.fields)
    }

    @Test fun keepsUneditedPropertiesAndRecurrenceOverrides() {
        val raw = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Vikunja Todo App//EN
            BEGIN:VTODO
            UID:server-id
            SUMMARY:任务
            DUE;VALUE=DATE:20261202
            RRULE:FREQ=DAILY
            PRIORITY:7
            BEGIN:VALARM
            DESCRIPTION:提醒
            TRIGGER:-PT30M
            END:VALARM
            END:VTODO
            BEGIN:VTODO
            UID:server-id
            RECURRENCE-ID;VALUE=DATE:20261203
            SUMMARY:例外
            END:VTODO
            END:VCALENDAR
        """.trimIndent()
        val todo = checkNotNull(CalendarTodo.parse(raw, at))
        val changed = todo.update(todo.fields.copy(due = null, completed = at), at)
        assertTrue(changed.contains("DUE:\r\n"))
        assertTrue(changed.contains("PRIORITY:7"))
        assertTrue(changed.contains("TRIGGER:-PT30M"))
        assertTrue(changed.contains("SUMMARY:例外"))
        assertEquals(1, changed.lineSequence().count { it == "STATUS:COMPLETED" })
        assertNull(CalendarTodo.parse(changed, at)?.fields?.due)
    }

    @Test fun usesPhoneCalendarDateForVikunjaUtcDueDates() {
        val previousZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val deadline = baseline.copy(due = "2026-12-02")
            val raw = CalendarTodo.create("fixed-id", deadline, at, at, vikunja = true)
            assertTrue(raw.contains("DUE:20261201T160000Z"))
            val todo = checkNotNull(CalendarTodo.parse(raw, at))
            assertEquals(deadline.due, todo.fields.due)
            val changed = todo.update(deadline.copy(due = "2026-12-03"), at)
            assertTrue(changed.contains("DUE:20261202T160000Z"))
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }

    @Test fun combinesIndependentEditsAndReturnsBothSidesForCompetingFields() {
        val local = baseline.copy(title = "本机", completed = at)
        val remote = baseline.copy(note = "服务端")
        val combined = mergeFields(baseline, local, remote)
        assertTrue(combined.conflicts.isEmpty())
        assertEquals(local.copy(note = remote.note), combined.fields)
        val conflicted = remote.copy(title = "远端")
        assertEquals(listOf(CalDavField.title), mergeFields(baseline, local, conflicted).conflicts)
        assertEquals(conflicted.copy(completed = at), mergeFields(baseline, local, conflicted, false).fields)
        assertEquals(local.copy(note = remote.note), mergeFields(baseline, local, conflicted, true).fields)
        assertTrue(mergeFields(baseline, local, conflicted, true).conflicts.isEmpty())
        assertTrue(mergeFields(baseline, local, conflicted, false).conflicts.isEmpty())
    }

    @Test fun discoversVikunjaProjectAndUsesConditionalDavWrites() = runBlocking {
        val origin = "https://todo.example.test"
        val endpoint = "$origin/api/v1/dav/principals/user/"
        val collection = "$origin/api/v1/dav/projects/9/"
        val href = "${collection}remote.ics"
        val raw = CalendarTodo.create("remote", baseline, at, at)
        val requests = mutableListOf<String>()
        val http = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            requests.add("${request.method} ${request.url}")
            assertNotNull(request.header("Authorization"))
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            val xml = when (request.method) {
                "PROPFIND" -> if (request.url.toString() == endpoint) dav(
                    "/dav/principals/user/",
                    "<C:calendar-home-set><D:href>/dav/projects/</D:href></C:calendar-home-set>",
                ) else dav(
                    "/dav/projects/9/",
                    """<D:displayname>我的项目</D:displayname><D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>""",
                )
                "REPORT" -> {
                    val sink = Buffer().also { request.body!!.writeTo(it) }
                    assertTrue(sink.readUtf8().contains("name=\"VTODO\""))
                    dav("/dav/projects/9/remote.ics", "<D:getetag>&quot;1&quot;</D:getetag><C:calendar-data><![CDATA[$raw]]></C:calendar-data>")
                }
                "PUT" -> {
                    if (request.url.toString() == href) assertEquals("\"1\"", request.header("If-Match"))
                    else assertEquals("*", request.header("If-None-Match"))
                    return@addInterceptor response.code(204).body("".toResponseBody()).build()
                }
                "DELETE" -> {
                    assertEquals("\"1\"", request.header("If-Match"))
                    return@addInterceptor response.code(204).body("".toResponseBody()).build()
                }
                else -> error("Unexpected method ${request.method}")
            }
            response.code(207).body(xml.toResponseBody()).build()
        }.build()
        val client = CalDavClient(CalDavClient.credentials(endpoint, "user", "secret"), http)
        assertEquals(listOf(CalDavCollection(collection, "我的项目")), client.discover())
        val remote = client.list(collection, at).tasks.getValue("remote")
        assertEquals(href, remote.url)
        assertEquals(baseline, remote.todo.fields)
        client.put(collection, href, remote.etag, raw)
        client.put(collection, CalDavClient.newResource(collection, "new"), null, raw)
        client.delete(collection, href, checkNotNull(remote.etag))
        assertEquals(6, requests.size)
    }

    @Test fun acceptsCurrentVikunjaPathsWhenGivenThePreviousAddress() = runBlocking {
        val origin = "https://todo.example.test"
        val endpoint = "$origin/api/v1/dav/principals/user/"
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val result = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            val xml = when (request.url.encodedPath) {
                "/api/v1/dav/principals/user/" -> return@addInterceptor result.code(404).body("".toResponseBody()).build()
                "/dav/principals/user/" -> dav("/dav/projects", """
                    <D:resourcetype><D:collection/></D:resourcetype>
                    <C:calendar-home-set><D:href>/dav/projects</D:href></C:calendar-home-set>
                    <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                """.trimIndent())
                "/dav/projects" -> {
                    assertEquals("1", request.header("Depth"))
                    dav("/dav/projects/9", """
                        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                        <D:displayname>项目</D:displayname>
                        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                    """.trimIndent())
                }
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
            result.code(207).body(xml.toResponseBody()).build()
        }.build()
        val client = CalDavClient(CalDavClient.credentials(endpoint, "user", "secret"), http)
        assertEquals(listOf(CalDavCollection("$origin/dav/projects/9/", "项目")), client.discover())
    }

    @Test fun discoversAnICloudTaskListOnItsShardAndNormalizesResourceLinks() = runBlocking {
        val endpoint = "https://caldav.icloud.com/"
        val home = "https://p49-caldav.icloud.com/123/calendars/"
        val collection = "${home}todos/"
        val sharedHref = "${endpoint}123/calendars/todos/remote.ics"
        val resourceHref = "${collection}remote.ics"
        val raw = CalendarTodo.create("remote", baseline, at, at)
        val calendarType = "<D:resourcetype><D:collection/><C:calendar/></D:resourcetype>"
        val requests = mutableListOf<String>()
        val http = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            requests.add("${request.method} $url")
            assertNotNull(request.header("Authorization"))
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            val body = when (url) {
                endpoint -> dav("/", "<D:current-user-principal><D:href>/123/principal/</D:href></D:current-user-principal>")
                "${endpoint}123/principal/" -> dav("/123/principal/", "<C:calendar-home-set><D:href>$home</D:href></C:calendar-home-set>")
                home -> {
                    assertEquals("1", request.header("Depth"))
                    davReport(
                        davEntry("${home}events/", "$calendarType<C:supported-calendar-component-set><C:comp name=\"VEVENT\"/></C:supported-calendar-component-set>"),
                        davEntry(collection, "$calendarType<D:displayname>待办</D:displayname><C:supported-calendar-component-set><C:comp name=\"VTODO\"/></C:supported-calendar-component-set>"),
                    )
                }
                collection -> dav(sharedHref, "<D:getetag>&quot;1&quot;</D:getetag>")
                resourceHref -> return@addInterceptor response.code(307).header("Location", sharedHref).body("".toResponseBody()).build()
                sharedHref -> return@addInterceptor response.code(200).header("ETag", "\"1\"").body(raw.toResponseBody()).build()
                else -> error("Unexpected request $url")
            }
            response.code(207).body(body.toResponseBody()).build()
        }.build()
        val client = CalDavClient(CalDavClient.credentials(endpoint, "user@icloud.com", "test-password"), http)
        assertEquals(listOf(CalDavCollection(collection, "待办")), client.discover())
        val resource = client.list(collection, at).tasks.getValue("remote")
        assertEquals(resourceHref, resource.url)
        assertEquals(baseline, resource.todo.fields)
        assertEquals(listOf("REPORT $collection", "GET $resourceHref", "GET $sharedHref"), requests.takeLast(3))
    }

    @Test fun rejectsICloudRedirectsOutsideTrustedHttpsEndpoints() = runBlocking {
        val endpoint = "https://caldav.icloud.com/123/principal/"
        for (redirect in listOf(
            "https://p49-caldav.icloud.com.example.test/",
            "https://p49-caldav.icloud.com:8443/",
            "http://p49-caldav.icloud.com/",
        )) {
            val http = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
                val request = chain.request()
                assertEquals(endpoint, request.url.toString())
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Moved")
                    .code(307).header("Location", redirect).body("".toResponseBody()).build()
            }.build()
            val client = CalDavClient(CalDavClient.credentials(endpoint, "user@icloud.com", "test-password"), http)
            assertTrue(runCatching { client.discover() }.exceptionOrNull() is DavFailure)
        }
    }

    @Test fun discoversTodosAcrossACustomServersCalendarHomes() = runBlocking {
        val origin = "https://calendars.example.test"
        val calendarType = "<D:resourcetype><D:collection/><C:calendar/></D:resourcetype>"
        val http = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            val body = when (request.url.encodedPath) {
                "/" -> return@addInterceptor response.code(405).body("".toResponseBody()).build()
                "/.well-known/caldav" -> return@addInterceptor response.code(301).header("Location", "/groupware/dav/entry/").body("".toResponseBody()).build()
                "/groupware/dav/entry/" -> dav("/groupware/dav/entry/", "<C:calendar-home-set><D:href>/dav/personal/</D:href><D:href>/dav/shared/</D:href></C:calendar-home-set>")
                "/dav/personal/" -> dav("/dav/personal/events/", "$calendarType<C:supported-calendar-component-set><C:comp name=\"VEVENT\"/></C:supported-calendar-component-set>")
                "/dav/shared/" -> dav("/dav/shared/tasks/", "$calendarType<C:supported-calendar-component-set><C:comp name=\"VTODO\"/></C:supported-calendar-component-set>")
                else -> error("Unexpected request ${request.url}")
            }
            response.code(207).body(body.toResponseBody()).build()
        }.build()
        val client = CalDavClient(CalDavClient.credentials(origin, "user", "test-token"), http)
        assertEquals(listOf(CalDavCollection("$origin/dav/shared/tasks/", "tasks")), client.discover())
    }

    @Test fun preparesPlainNotesForVikunjaMarkdownRoundTrips() {
        val fields = baseline.copy(note = "第一行\n第二行含有一个反斜线\\", due = null)
        val payload = CalendarTodo.create("test", fields, at, at, vikunja = true)
        assertTrue(payload.contains("DESCRIPTION:第一行  \\n第二行"))
        val serverCalendar = payload.replace("PRODID:-//Yixin//Android//EN", "PRODID:-//Vikunja Todo App//EN")
        assertEquals(fields, CalendarTodo.parse(serverCalendar, at)?.fields)
    }

    @Test fun followsContinuationTokensAndKeepsExplicitDeletions() = runBlocking {
        val collection = "https://todo.example.test/dav/list/"
        val raw = CalendarTodo.create("changed", baseline, at, at)
        var reports = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("REPORT", request.method)
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val xml = if (++reports == 1) {
                assertTrue(body.contains("<D:sync-token>urn:test:initial</D:sync-token>"))
                """<D:response><D:href>/dav/list/removed.ics</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>
                    <D:response><D:href>/dav/list/</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>
                    <D:sync-token>urn:test:next&amp;page</D:sync-token>"""
            } else {
                assertTrue(body.contains("<D:sync-token>urn:test:next&amp;page</D:sync-token>"))
                """<D:response><D:href>/dav/list/changed.ics</D:href><D:propstat>
                   <D:prop><D:getetag>"1"</D:getetag><C:calendar-data><![CDATA[$raw]]></C:calendar-data></D:prop>
                   <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
                   <D:sync-token>urn:test:final</D:sync-token>"""
            }
            val report = """<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$xml</D:multistatus>"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
                .code(207).body(report.toResponseBody()).build()
        }.build()
        val client = CalDavClient(CalDavClient.credentials(collection, "user", "secret"), http)
        val delta = checkNotNull(client.changes(collection, "urn:test:initial", at))
        assertEquals(2, reports)
        assertEquals("urn:test:final", delta.token)
        assertEquals(0, delta.skipped)
        assertEquals(setOf("${collection}removed.ics"), delta.removed)
        assertEquals(baseline, delta.tasks.getValue("changed").todo.fields)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsXmlDocumentType() {
        parseMultiStatus("""<!DOCTYPE D:multistatus SYSTEM "file:///etc/hosts"><D:multistatus xmlns:D="DAV:"/>""")
    }

    @Test fun refusesAddressesOutsideTheAccountOrigin() = runBlocking {
        val endpoint = "https://todo.example.test/dav/"
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("Moved")
                .code(307).header("Location", "https://different.example.test/").body("".toResponseBody()).build()
        }.build()
        val result = runCatching { CalDavClient(CalDavClient.credentials(endpoint, "user", "secret"), http).discover() }
        assertTrue(result.exceptionOrNull() is DavFailure)
    }

    private fun dav(href: String, properties: String) = davReport(davEntry(href, properties))

    private fun davReport(vararg entries: String) =
        """<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">${entries.joinToString("")}</D:multistatus>"""

    private fun davEntry(href: String, properties: String) = """
        <D:response>
        <D:href>$href</D:href><D:propstat><D:prop>$properties</D:prop><D:status>HTTP/1.1 200 OK</D:status>
        </D:propstat></D:response>
    """.trimIndent()
}
