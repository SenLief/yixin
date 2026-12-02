package cn.yixin.todo

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.yixin.data.CalDavConflict
import cn.yixin.data.CalDavField
import cn.yixin.data.ConflictKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun CalDavSettings(model: YixinViewModel) {
    val status by model.syncStatus.collectAsStateWithLifecycle()
    val deck by model.state.collectAsStateWithLifecycle()
    val connected = status.collection
    var configure by rememberSaveable { mutableStateOf(false) }
    var disconnect by remember { mutableStateOf(false) }
    var conflict by remember { mutableStateOf<CalDavConflict?>(null) }
    var endpoint by rememberSaveable(status.endpoint) { mutableStateOf(status.endpoint) }
    var username by rememberSaveable(status.username) { mutableStateOf(status.username) }
    var secret by remember { mutableStateOf("") }
    var selected by remember(status.candidates) { mutableStateOf(status.candidates.firstOrNull()) }
    LaunchedEffect(connected, status.candidates) {
        if (connected != null && status.candidates.isEmpty() && status.issue == null) {
            configure = false
            secret = ""
        }
    }

    DisposableEffect(model) {
        onDispose { model.cancelCalDavDiscovery() }
    }

    ScrollPage("CalDAV 同步", model::back) {
        if (status.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        status.issue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (connected != null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(connected.name, style = MaterialTheme.typography.titleLarge)
                Text(status.username, style = MaterialTheme.typography.bodyMedium)
                status.lastSync?.let { Text("上次同步 ${syncTime(it)}", color = LocalYixinColors.current.muted) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = model::refreshCalDav, enabled = !status.busy) { Text("立即同步") }
                    OutlinedButton(onClick = {
                        configure = !configure
                        if (!configure) {
                            secret = ""
                            model.cancelCalDavDiscovery()
                        }
                    }, enabled = !status.busy) { Text("更改连接") }
                }
            }
        }
        if (connected == null || configure) {
            Text("填入服务提供的 CalDAV 地址。Vikunja 的地址和专用令牌可在其 CalDAV 设置中获取。")
            OutlinedTextField(
                endpoint, { endpoint = it; model.cancelCalDavDiscovery() }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("CalDAV 地址") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                enabled = !status.busy,
            )
            OutlinedTextField(
                username, { username = it; model.cancelCalDavDiscovery() }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("用户名") }, enabled = !status.busy,
            )
            OutlinedTextField(
                secret, { secret = it; model.cancelCalDavDiscovery() }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("密码或令牌") }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !status.busy,
            )
            if (status.candidates.isEmpty()) {
                Button(
                    onClick = { model.discoverCalDav(endpoint, username, secret) },
                    enabled = !status.busy && endpoint.isNotBlank() && username.isNotBlank() && secret.isNotBlank(),
                ) { Text("查找待办列表") }
            } else if (selected != null) {
                ChoiceField("同步到哪个列表", checkNotNull(selected), status.candidates, { it.name }) { selected = it }
                Text("开启后，新建任务和此列表的修改会同步到服务端。已有的本机任务会留在本机。")
                Button(onClick = { selected?.let(model::connectCalDav) }, enabled = !status.busy) { Text("连接并同步") }
            }
        }
        if (status.conflicts.isNotEmpty()) {
            Text("需要处理的同步冲突", style = MaterialTheme.typography.titleMedium)
            for (item in status.conflicts) {
                OutlinedButton(onClick = { conflict = item }, enabled = !status.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(item.title)
                }
            }
        }
        if (connected != null) {
            TextButton(onClick = { disconnect = true }, enabled = !status.busy) { Text("断开连接") }
        }
    }

    if (disconnect) AlertDialog(
        onDismissRequest = { disconnect = false }, title = { Text("断开 CalDAV 连接？") },
        text = { Text("本机卡片和待同步修改会保留。重新连接这个列表后可以继续同步。") },
        confirmButton = { TextButton(onClick = { disconnect = false; model.disconnectCalDav() }) { Text("断开") } },
        dismissButton = { TextButton(onClick = { disconnect = false }) { Text("取消") } },
    )
    conflict?.takeIf { it in status.conflicts }?.let { item ->
        val text = when (item.kind) {
            ConflictKind.fields -> "本机和服务端都修改了${item.differences.joinToString("、") { it.label }}。请选择要保留的一方。"
            ConflictKind.removedRemotely -> "服务端删除了这件任务，但本机还有修改。保留本机会在服务端新建一件任务。"
            ConflictKind.uncertainCompletion -> "上次写回中断，服务端可能已把重复任务推进到下一次。请选择保留服务端状态，或再次标记完成。"
            ConflictKind.removedLocally -> "本机删除了这件任务，但服务端还有修改。保留本机会删除服务端任务。"
        }
        AlertDialog(
            onDismissRequest = { conflict = null }, title = { Text(item.title) },
            text = {
                val task = deck?.task(item.taskId)
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text)
                    for (field in item.differences) {
                        val local = when (field) {
                            CalDavField.title -> task?.title
                            CalDavField.note -> task?.note
                            CalDavField.due -> task?.dueDate
                        }
                        val remote = item.serverValue(field)
                        Text(field.label, style = MaterialTheme.typography.labelLarge)
                        Text("本机 · ${local.summary()}")
                        Text("服务端 · ${remote.summary()}")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { conflict = null; model.resolveCalDav(item, true) }) { Text("保留本机") } },
            dismissButton = { TextButton(onClick = { conflict = null; model.resolveCalDav(item, false) }) { Text("保留服务端") } },
        )
    }
}

private fun String?.summary() = when {
    isNullOrEmpty() -> "空"
    length > 220 -> take(220) + "…"
    else -> this
}

private fun syncTime(time: Long) = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))
