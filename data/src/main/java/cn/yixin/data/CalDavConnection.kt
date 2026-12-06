package cn.yixin.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class CalDavStatus(
    val collection: CalDavCollection? = null,
    val endpoint: String = "",
    val username: String = "",
    val candidates: List<CalDavCollection> = emptyList(),
    val busy: Boolean = false,
    val lastSync: Long? = null,
    val issue: String? = null,
    val conflicts: List<CalDavConflict> = emptyList(),
    val conflictPolicy: CalDavConflictPolicy = CalDavConflictPolicy.manual,
)

class CalDavConnection(context: Context, private val repo: RoomDeckRepository) {
    private val vault = CalDavVault(context.applicationContext)
    private val mutex = Mutex()
    private val status = MutableStateFlow(CalDavStatus())
    val state = status.asStateFlow()
    private var active: SavedConnection? = null
    private var connecting: CalDavCredentials? = null
    private var loaded = false
    private var retryAt = 0L
    private var retryDelay = 0L

    val scope: String? get() = state.value.collection?.let { scopeFor(it.url, state.value.username) }

    suspend fun open() = mutex.withLock {
        if (loaded) return@withLock
        val policy = withContext(Dispatchers.IO) { vault.loadPolicy() }
        status.value = status.value.copy(conflictPolicy = policy)
        loaded = true
        try {
            active = withContext(Dispatchers.IO) { vault.load() }
            active?.let { status.value = it.status(policy) }
        } catch (error: CancellationException) {
            loaded = false
            throw error
        } catch (_: Exception) {
            status.value = CalDavStatus(issue = "无法读取保存的 CalDAV 凭据，请重新连接。", conflictPolicy = policy)
        }
    }

    suspend fun discover(endpoint: String, username: String, secret: String) = operation {
        connecting = null
        status.value = status.value.copy(candidates = emptyList())
        val credentials = CalDavClient.credentials(endpoint, username, secret)
        val collections = CalDavClient(credentials).discover()
        if (collections.isEmpty()) throw DavFailure(0, "没有找到支持待办（VTODO）的列表。请检查服务是否提供待办同步。")
        connecting = credentials
        status.value = status.value.copy(candidates = collections)
    }

    suspend fun connect(collection: CalDavCollection) = operation {
        val credentials = connecting ?: return@operation
        require(collection in status.value.candidates) { "请先查找可用的待办列表。" }
        val connection = SavedConnection(credentials, collection)
        withContext(Dispatchers.IO) { vault.save(connection) }
        active = connection
        connecting = null
        status.value = connection.status(status.value.conflictPolicy).copy(busy = true)
        sync(connection, forceFull = true)
    }

    suspend fun cancelDiscovery() = mutex.withLock {
        connecting = null
        status.value = status.value.copy(candidates = emptyList())
    }

    suspend fun disconnect() = operation {
        withContext(Dispatchers.IO) { vault.clear() }
        active = null
        connecting = null
        status.value = CalDavStatus(busy = true, conflictPolicy = status.value.conflictPolicy)
    }

    suspend fun setConflictPolicy(policy: CalDavConflictPolicy) = mutex.withLock {
        if (status.value.conflictPolicy == policy) return@withLock
        execute {
            withContext(Dispatchers.IO) { vault.savePolicy(policy) }
            status.value = status.value.copy(conflictPolicy = policy)
            val session = active ?: return@execute
            if (policy != CalDavConflictPolicy.manual && status.value.conflicts.isNotEmpty()) {
                sync(session)
            }
        }
    }

    suspend fun refresh(manual: Boolean = false) = mutex.withLock {
        val session = active ?: return@withLock
        if (!manual && android.os.SystemClock.elapsedRealtime() < retryAt) return@withLock
        execute { sync(session, forceFull = manual) }
    }

    suspend fun resolve(conflict: CalDavConflict, useLocal: Boolean) = operation {
        val session = active ?: return@operation
        if (conflict !in status.value.conflicts) return@operation
        session.engine().resolve(conflict, useLocal)
        status.value = status.value.copy(conflicts = status.value.conflicts - conflict)
        sync(session)
    }

    suspend fun resolveAll(useLocal: Boolean) = operation {
        val session = active ?: return@operation
        val pending = status.value.conflicts
        if (pending.isEmpty()) return@operation
        session.engine().resolveAll(pending, useLocal)
        status.value = status.value.copy(conflicts = emptyList())
        sync(session)
    }

    private suspend fun sync(session: SavedConnection, forceFull: Boolean = false) {
        val result = session.engine().run(forceFull)
        retryDelay = 0
        retryAt = 0
        status.value = status.value.copy(
            lastSync = if (result.issue == null) System.currentTimeMillis() else status.value.lastSync,
            conflicts = result.conflicts,
            issue = result.issue,
        )
    }

    private fun SavedConnection.engine() = CalDavSync(
        repo, CalDavClient(credentials), collection, scopeFor(collection.url, credentials.username),
        status.value.conflictPolicy,
    )

    private suspend fun operation(action: suspend () -> Unit) = mutex.withLock { execute(action) }

    private suspend fun execute(action: suspend () -> Unit) {
        status.value = status.value.copy(busy = true, issue = null)
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            status.value = status.value.copy(issue = when (error) {
                is DavFailure, is IllegalArgumentException -> error.message ?: "CalDAV 操作失败。"
                is IOException -> "无法连接 CalDAV，待同步的修改已保存在本机。"
                else -> "CalDAV 操作失败，请重试。"
            })
            retryDelay = when ((error as? DavFailure)?.status) {
                401, 403 -> 300_000L
                429 -> 60_000L
                else -> (retryDelay * 2).coerceIn(20_000L, 300_000L)
            }
            retryAt = android.os.SystemClock.elapsedRealtime() + retryDelay
        } finally {
            status.value = status.value.copy(busy = false)
        }
    }
}

private class SavedConnection(val credentials: CalDavCredentials, val collection: CalDavCollection) {
    fun status(policy: CalDavConflictPolicy) = CalDavStatus(
        collection = collection,
        endpoint = credentials.endpoint,
        username = credentials.username,
        conflictPolicy = policy,
    )
}

private fun scopeFor(collection: String, username: String): String =
    MessageDigest.getInstance("SHA-256").digest("$collection\n$username".toByteArray()).joinToString("") { "%02x".format(it) }

private class CalDavVault(context: Context) {
    private val prefs = context.getSharedPreferences("caldav", Context.MODE_PRIVATE)
    private val alias = "yixin-caldav-credentials-v1"
    private val encryption = "AES/GCM/NoPadding"

    fun load(): SavedConnection? {
        val stored = prefs.getString("connection", null) ?: return null
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(encryption)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val value = JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        val credentials = CalDavClient.credentials(value.getString("endpoint"), value.getString("username"), value.getString("secret"))
        return SavedConnection(credentials, CalDavCollection(value.getString("url"), value.getString("name")))
    }

    fun save(connection: SavedConnection) {
        val (credentials, collection) = connection.credentials to connection.collection
        val value = JSONObject().put("endpoint", credentials.endpoint).put("username", credentials.username)
            .put("secret", credentials.secret).put("url", collection.url).put("name", collection.name).toString()
        val cipher = Cipher.getInstance(encryption)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val bytes = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("connection", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
    }

    fun clear() { check(prefs.edit().remove("connection").commit()) }

    fun loadPolicy(): CalDavConflictPolicy =
        prefs.getString("conflict_policy", null)
            ?.let { name -> CalDavConflictPolicy.entries.firstOrNull { it.name == name } }
            ?: CalDavConflictPolicy.manual

    fun savePolicy(policy: CalDavConflictPolicy) {
        check(prefs.edit().putString("conflict_policy", policy.name).commit())
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
}
