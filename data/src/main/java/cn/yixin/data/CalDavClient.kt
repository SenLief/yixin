package cn.yixin.data

import java.io.IOException
import java.io.StringReader
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.xml.sax.InputSource

data class CalDavCollection(val url: String, val name: String) {
    override fun toString() = name
}

internal class CalDavCredentials(val endpoint: String, val username: String, val secret: String)

internal class DavFailure(val status: Int, message: String) : IOException(message)

internal data class RemoteTodo(val url: String, val etag: String?, val todo: CalendarTodo)

internal data class RemoteListing(
    val tasks: Map<String, RemoteTodo>,
    val skipped: Int,
    val unchanged: Set<String>,
    val otherComponents: Set<String>,
    val removed: Set<String>,
    val token: String?,
) {
    val hasEntries: Boolean
        get() = tasks.isNotEmpty() || unchanged.isNotEmpty() || otherComponents.isNotEmpty() ||
            removed.isNotEmpty() || skipped != 0
}

private const val DAV = "DAV:"
private const val CALDAV = "urn:ietf:params:xml:ns:caldav"
private const val MAX_BYTES = 16L * 1024 * 1024
private val iCloudShard = Regex("p[0-9]{1,3}-caldav\\.icloud\\.com")
private val legacyVikunjaApi = Regex("/api/v[0-9]+(?=/dav(?:/?$|/(?:principals|projects)(?:/|$)))")
private val xml = "application/xml; charset=utf-8".toMediaType()
private val ical = "text/calendar; charset=utf-8".toMediaType()
private val properties = """<D:prop><D:resourcetype/><D:displayname/><D:current-user-principal/><C:calendar-home-set/><C:supported-calendar-component-set/></D:prop>"""
private fun calendarQuery(includeData: Boolean) = """
    <C:calendar-query xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
      <D:prop><D:getetag/>${calendarDataProperty(includeData)}</D:prop>
      <C:filter><C:comp-filter name="VCALENDAR"><C:comp-filter name="VTODO"/></C:comp-filter></C:filter>
    </C:calendar-query>
""".trimIndent()
private fun calendarDataProperty(includeData: Boolean) = if (includeData) "<C:calendar-data/>" else ""
private fun syncQuery(token: String?, includeData: Boolean) = """
    <D:sync-collection xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
      <D:sync-token>${token.orEmpty().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</D:sync-token>
      <D:sync-level>1</D:sync-level>
      <D:prop><D:getetag/>${calendarDataProperty(includeData)}</D:prop>
    </D:sync-collection>
""".trimIndent()

internal class CalDavClient(
    private val credentials: CalDavCredentials,
    private val http: OkHttpClient = sharedHttp,
) {
    private val endpoint = checkNotNull(credentials.endpoint.toHttpUrlOrNull())
    private val auth = Credentials.basic(credentials.username, credentials.secret, Charsets.UTF_8)

    suspend fun discover(): List<CalDavCollection> = withContext(Dispatchers.IO) {
        val visited = mutableSetOf<HttpUrl>()
        val start = runCatching { findCollections(endpoint, visited, 0) }
        val error = start.exceptionOrNull()
        if (error is DavFailure && error.status in listOf(401, 403, 429)) throw error
        val found = start.getOrNull().orEmpty()
        if (found.isNotEmpty()) return@withContext found
        // Vikunja now exposes /dav without the API version segment that older clients stored.
        val legacyPath = endpoint.encodedPath
        val currentPath = legacyPath.replace(legacyVikunjaApi, "")
        if (error is DavFailure && error.status == 404 && currentPath != legacyPath) {
            return@withContext findCollections(endpoint.newBuilder().encodedPath(currentPath).build(), visited, 0)
        }
        if (endpoint.encodedPath == "/") {
            try {
                return@withContext findCollections(endpoint.resolve("/.well-known/caldav")!!, visited, 0)
            } catch (error: DavFailure) {
                if (start.isFailure || error.status !in listOf(404, 405)) throw error
            }
        }
        start.getOrThrow()
    }

    private fun findCollections(url: HttpUrl, visited: MutableSet<HttpUrl>, hops: Int): List<CalDavCollection> {
        if (hops == 5 || !visited.add(url)) return emptyList()
        val first = propfind(url, "0")
        first.entries.filter { it.supportsTodos() }.map { it.collection(first.url) }.let {
            if (it.isNotEmpty()) return it.distinctBy(CalDavCollection::url)
        }
        val homes = first.entries.flatMap { it.links(CALDAV, "calendar-home-set") }.distinct()
        if (homes.isNotEmpty()) return homes.flatMap { home ->
            val lists = propfind(resolve(first.url, home), "1")
            lists.entries.filter { it.supportsTodos() }.map { it.collection(lists.url) }
        }.distinctBy(CalDavCollection::url)
        val principal = first.entries.firstNotNullOfOrNull { it.link(DAV, "current-user-principal") }
        if (principal != null && resolve(first.url, principal) != first.url) {
            val lists = findCollections(resolve(first.url, principal), visited, hops + 1)
            if (lists.isNotEmpty()) return lists
        }
        val lists = propfind(first.url, "1")
        return lists.entries.filter { it.supportsTodos() }.map { it.collection(lists.url) }.distinctBy(CalDavCollection::url)
    }

    suspend fun list(collection: String, now: Long, knownEtags: Map<String, String>? = null): RemoteListing = withContext(Dispatchers.IO) {
        val url = resolve(endpoint, collection)
        val response = call("REPORT", url, calendarQuery(knownEtags == null), xml, "Depth" to "1")
        val entries = multistatus(response).entries.map { url.normalizeResourceHost(resolve(response.url, it.href)) to it }
        readListing(url, entries, knownEtags.orEmpty(), null, now)
    }

    // An empty token starts a snapshot. A nonempty token reports only changes since that snapshot.
    suspend fun changes(
        collection: String,
        token: String?,
        now: Long,
        knownEtags: Map<String, String> = emptyMap(),
        includeData: Boolean = false,
    ): RemoteListing? = withContext(Dispatchers.IO) {
        val url = resolve(endpoint, collection)
        val entries = linkedMapOf<HttpUrl, DavEntry>()
        val seenTokens = hashSetOf(token)
        var nextToken = token
        var reportSize = 0L
        repeat(64) {
            val response = call("REPORT", url, syncQuery(nextToken, includeData), xml, "Depth" to "0")
            if (response.status in setOf(400, 403, 405, 409, 412, 415, 422, 501)) return@withContext null
            reportSize += response.body.length
            if (reportSize > MAX_BYTES) return@withContext null
            val report = multistatus(response)
            val following = report.token ?: return@withContext null
            var partial = false
            for (entry in report.entries) {
                val href = url.normalizeResourceHost(resolve(response.url, entry.href))
                if (entry.status == 507 && href.isSameCollection(url)) partial = true
                else entries[href] = entry
            }
            if (!partial) return@withContext readListing(url, entries.toList(), knownEtags, following, now)
            if (!seenTokens.add(following)) return@withContext null
            nextToken = following
        }
        null
    }

    private fun readListing(
        url: HttpUrl,
        entries: List<Pair<HttpUrl, DavEntry>>,
        knownEtags: Map<String, String>,
        token: String?,
        now: Long,
    ): RemoteListing {
        val todos = linkedMapOf<String, RemoteTodo>()
        val unchanged = mutableSetOf<String>()
        val otherComponents = mutableSetOf<String>()
        val removed = mutableSetOf<String>()
        var skipped = 0
        for ((href, entry) in entries) {
            if (token != null && (entry.status == 404 || entry.status == 410) && !href.isSameCollection(url)) {
                checkChild(url, href)
                removed.add(href.toString())
                continue
            }
            if (entry.status != null && entry.status !in 200..299) {
                skipped++
                continue
            }
            if (href.isSameCollection(url) || entry.isCollection()) continue
            checkChild(url, href)
            val etag = strongEtag(entry.property(DAV, "getetag")?.textContent)
            if (etag != null && etag == knownEtags[href.toString()]) {
                unchanged.add(href.toString())
                continue
            }
            val data = entry.property(CALDAV, "calendar-data")?.textContent
            val parsed = try {
                val resource = if (data == null) getResource(url, href) else DavResponse(href, 200, etag, data)
                if (resource == null) {
                    skipped++
                    continue
                }
                parseTask(resource.url, resource.etag, resource.body, now)
            } catch (error: DavFailure) {
                if (error.status != 0) throw error
                skipped++
                continue
            }
            if (parsed == null) {
                otherComponents.add(href.toString())
                continue
            }
            if (todos.putIfAbsent(parsed.todo.uid, parsed) != null) {
                throw DavFailure(0, "服务端在同一列表中返回了重复的任务 UID。")
            }
        }
        return RemoteListing(todos, skipped, unchanged, otherComponents, removed, token)
    }

    suspend fun fetch(collection: String, href: String, now: Long): RemoteTodo? = withContext(Dispatchers.IO) {
        val url = resolve(endpoint, href)
        val response = getResource(resolve(endpoint, collection), url) ?: return@withContext null
        parseTask(response.url, response.etag, response.body, now)
            ?: throw DavFailure(0, "服务端资源已变更为其他日历类型。")
    }

    private fun getResource(collection: HttpUrl, href: HttpUrl): DavResponse? {
        checkChild(collection, href)
        val response = call("GET", href)
        if (response.status == 404 || response.status == 410) return null
        requireStatus(response, 200)
        val resource = collection.normalizeResourceHost(response.url)
        checkChild(collection, resource)
        return response.copy(url = resource)
    }

    suspend fun put(collection: String, href: String, etag: String?, content: String): Int =
        withContext(Dispatchers.IO) {
            val url = resolve(endpoint, href)
            checkChild(resolve(endpoint, collection), url)
            val condition = if (etag == null) "If-None-Match" to "*" else "If-Match" to etag
            val response = call("PUT", url, content, ical, condition)
            if (response.status !in listOf(404, 409, 412)) requireStatus(response, 200, 201, 204)
            response.status
        }

    suspend fun delete(collection: String, href: String, etag: String): Int = withContext(Dispatchers.IO) {
        val url = resolve(endpoint, href)
        checkChild(resolve(endpoint, collection), url)
        val response = call("DELETE", url, headers = arrayOf("If-Match" to etag))
        if (response.status !in listOf(404, 410, 409, 412)) requireStatus(response, 200, 204)
        response.status
    }

    private fun parseTask(url: HttpUrl, etag: String?, body: String, now: Long): RemoteTodo? = try {
        require(body.length <= 1_048_576)
        CalendarTodo.parse(body, now)?.let { RemoteTodo(url.toString(), strongEtag(etag), it) }
    } catch (_: RuntimeException) {
        throw DavFailure(0, "服务端返回了一项无法安全读取的待办。已保留本机数据。")
    }

    private fun checkChild(collection: HttpUrl, resource: HttpUrl) {
        val prefix = collection.encodedPath.trimEnd('/') + "/"
        if (!resource.encodedPath.startsWith(prefix) || resource.encodedPath.removePrefix(prefix).let { it.isEmpty() || '/' in it } ||
            !sameOrigin(collection, resource) || resource.query != null
        ) throw DavFailure(0, "服务端返回了列表以外的任务地址。")
    }

    private fun DavEntry.collection(base: HttpUrl): CalDavCollection {
        val url = resolve(base, href).newBuilder().query(null).fragment(null).build().toString().trimEnd('/') + "/"
        return CalDavCollection(url, property(DAV, "displayname")?.textContent?.trim().orEmpty().ifEmpty { resolve(base, href).pathSegments.lastOrNull { it.isNotEmpty() } ?: "待办" })
    }

    private fun propfind(url: HttpUrl, depth: String): DavProperties {
        val request = """<D:propfind xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">$properties</D:propfind>"""
        val response = call("PROPFIND", url, request, xml, "Depth" to depth)
        return DavProperties(response.url, multistatus(response).entries)
    }

    private fun resolve(base: HttpUrl, href: String): HttpUrl {
        // Older Vikunja versions return DAV-relative paths without their API mount prefix.
        val mount = legacyVikunjaApi.find(base.encodedPath)?.let { base.encodedPath.take(it.range.last + 1) }
        val path = if (mount != null && href.startsWith("/dav/")) mount + href else href
        val target = base.resolve(path) ?: throw DavFailure(0, "服务端返回了无效的 CalDAV 地址。")
        val trustedOrigin = sameOrigin(endpoint, target) || (endpoint.isICloudCalDav() && target.isICloudCalDav())
        if (!trustedOrigin || target.username.isNotEmpty() || target.password.isNotEmpty()) {
            throw DavFailure(0, "服务端返回了其他站点的 CalDAV 地址。")
        }
        return target.newBuilder().fragment(null).build()
    }

    private fun call(
        method: String, url: HttpUrl, body: String? = null, type: okhttp3.MediaType? = null,
        vararg headers: Pair<String, String>,
    ): DavResponse {
        val readOnly = method in listOf("GET", "PROPFIND", "REPORT")
        var target = url
        repeat(5) {
            val request = Request.Builder().url(target).header("Authorization", auth).header("Cache-Control", "no-cache")
                .method(method, body?.toRequestBody(type))
            headers.forEach { (name, value) -> request.header(name, value) }
            val response = http.newCall(request.build()).execute()
            val redirect = try {
                response.use {
                    if (readOnly && response.code in listOf(301, 302, 307, 308)) {
                        response.header("Location") ?: throw DavFailure(0, "CalDAV 重定向缺少连接地址。")
                    } else {
                        val source = response.body?.source()
                        val text = if (readOnly && response.isSuccessful && source != null) {
                            if (source.request(MAX_BYTES + 1)) throw DavFailure(0, "CalDAV 响应太大，请选择较小的待办列表。")
                            source.readUtf8()
                        } else ""
                        return DavResponse(target, response.code, response.header("ETag"), text)
                    }
                }
            } finally {
                // HTTP/1.0 closes by default, even without a Connection header.
                if (response.protocol == Protocol.HTTP_1_0 && !response.header("Connection").equals("keep-alive", true)) {
                    http.connectionPool.evictAll()
                }
            }
            target = resolve(target, redirect)
        }
        throw DavFailure(0, "CalDAV 重定向次数过多。")
    }

    private fun multistatus(response: DavResponse): DavMultiStatus {
        requireStatus(response, 207)
        return try {
            parseMultiStatus(response.body)
        } catch (_: Exception) {
            throw DavFailure(0, "服务端返回了无效的 CalDAV 列表。")
        }
    }

    companion object {
        private val sharedHttp = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

        fun credentials(endpoint: String, username: String, secret: String): CalDavCredentials {
            val url = endpoint.trim().toHttpUrlOrNull()
            require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
                "请填写完整的 HTTPS CalDAV 地址。"
            }
            require(username.isNotBlank() && ':' !in username && secret.isNotBlank()) { "请填写用户名和密码或令牌。" }
            return CalDavCredentials(url.toString(), username.trim(), secret)
        }

        fun newResource(collection: String, uid: String): String =
            collection.toHttpUrlOrNull()!!.newBuilder().addPathSegment("$uid.ics").build().toString()
    }
}

internal fun strongEtag(value: String?) = value?.trim()?.takeIf { it.length > 2 && it.startsWith('"') && it.endsWith('"') }

private fun sameOrigin(a: HttpUrl, b: HttpUrl) = a.scheme == b.scheme && a.host == b.host && a.port == b.port
private fun HttpUrl.isICloudCalDav() = isHttps && port == 443 && (host == "caldav.icloud.com" || iCloudShard.matches(host))
// iCloud may use its shared host and the account shard interchangeably in resource hrefs.
private fun HttpUrl.normalizeResourceHost(resource: HttpUrl) =
    if (host != resource.host && isICloudCalDav() && resource.isICloudCalDav()) resource.newBuilder().host(host).build()
    else resource
private fun HttpUrl.isSameCollection(other: HttpUrl) = encodedPath.trimEnd('/') == other.encodedPath.trimEnd('/')
private data class DavResponse(val url: HttpUrl, val status: Int, val etag: String?, val body: String)
private data class DavProperties(val url: HttpUrl, val entries: List<DavEntry>)

private fun requireStatus(response: DavResponse, vararg expected: Int) {
    if (response.status in expected) return
    val message = when (response.status) {
        401 -> "CalDAV 验证失败，请检查用户名和密码或令牌。"
        403 -> "CalDAV 服务拒绝访问，请检查所选列表的权限。"
        404 -> "找不到 CalDAV 路径，请核对地址或列表。"
        429 -> "CalDAV 请求过于频繁，请稍后重试。"
        else -> "CalDAV 请求失败（HTTP ${response.status}）。"
    }
    throw DavFailure(response.status, message)
}

internal data class DavEntry(val href: String, val status: Int?, private val properties: List<Element>) {
    fun property(ns: String, tag: String) = properties.firstOrNull { it.namespaceURI == ns && it.localName == tag }
    fun links(ns: String, tag: String) = property(ns, tag)?.children().orEmpty()
        .filter { it.namespaceURI == DAV && it.localName == "href" }
        .map { it.textContent.trim() }
        .filter(String::isNotEmpty)
    fun link(ns: String, tag: String) = links(ns, tag).firstOrNull()
    fun isCollection() = property(DAV, "resourcetype")?.child(DAV, "collection") != null
    fun supportsTodos(): Boolean {
        if (property(DAV, "resourcetype")?.child(CALDAV, "calendar") == null) return false
        val supported = property(CALDAV, "supported-calendar-component-set") ?: return true
        return supported.children().any { it.namespaceURI == CALDAV && it.localName == "comp" && it.getAttribute("name").equals("VTODO", true) }
    }
}

internal data class DavMultiStatus(val entries: List<DavEntry>, val token: String?)

internal fun parseMultiStatus(body: String): DavMultiStatus {
    require("<!DOCTYPE" !in body)
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
    }
    val builder = factory.newDocumentBuilder().apply { setEntityResolver { _, _ -> error("不允许外部 XML 实体。") } }
    val root = builder.parse(InputSource(StringReader(body))).documentElement
    require(root.namespaceURI == DAV && root.localName == "multistatus")
    require(root.child(DAV, "error") == null) { "不完整的 CalDAV 响应。" }
    val entries = root.children().filter { it.namespaceURI == DAV && it.localName == "response" }.map { response ->
        val href = response.child(DAV, "href")?.textContent?.trim()?.takeIf(String::isNotEmpty) ?: error("空 CalDAV 地址。")
        val status = response.child(DAV, "status")?.textContent?.statusCode()
        val props = response.children().filter { it.namespaceURI == DAV && it.localName == "propstat" }.flatMap { propstat ->
            if (propstat.child(DAV, "status")?.textContent?.statusCode()?.let { it in 200..299 } == true) {
                propstat.child(DAV, "prop")?.children().orEmpty()
            } else emptyList()
        }
        require(status != null || response.child(DAV, "propstat") != null)
        DavEntry(href, status, props)
    }
    val token = root.child(DAV, "sync-token")?.textContent?.trim()?.takeIf(String::isNotEmpty)
    return DavMultiStatus(entries, token)
}

private fun String.statusCode() = trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
private fun Element.children() = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
private fun Element.child(namespace: String, name: String) = children().firstOrNull { it.namespaceURI == namespace && it.localName == name }
