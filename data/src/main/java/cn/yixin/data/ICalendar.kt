package cn.yixin.data

import cn.yixin.core.Task
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class SyncFields(val title: String, val note: String, val due: String?, val completed: Long?) {
    fun sameAs(other: SyncFields) = title == other.title && note == other.note && due == other.due &&
        (completed != null) == (other.completed != null)
}

internal fun Task.syncFields() = SyncFields(title, note, dueDate, completedAt)

enum class CalDavField(val label: String) {
    title("标题"), note("备注"), due("到期日")
}

internal data class MergeFields(val fields: SyncFields, val conflicts: List<CalDavField>)

internal fun mergeFields(
    base: SyncFields,
    local: SyncFields,
    remote: SyncFields,
    preferLocal: Boolean? = null,
): MergeFields {
    val conflicts = mutableListOf<CalDavField>()
    fun <T> choose(field: CalDavField, before: T, here: T, there: T): T = when {
        here == before -> there
        there == before || here == there -> here
        else -> {
            if (preferLocal == null) conflicts.add(field)
            if (preferLocal == false) there else here
        }
    }
    // The completion state is binary. A server may assign its own completion timestamp.
    val completed = if ((local.completed != null) == (base.completed != null)) remote.completed
    else if ((remote.completed != null) == (base.completed != null)) local.completed
    else remote.completed
    return MergeFields(
        SyncFields(
            choose(CalDavField.title, base.title, local.title, remote.title),
            choose(CalDavField.note, base.note, local.note, remote.note),
            choose(CalDavField.due, base.due, local.due, remote.due),
            completed,
        ),
        conflicts,
    )
}

private val dayFormat = DateTimeFormatter.BASIC_ISO_DATE
private val timeFormat = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
private val basicTime = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC)
private val folded = Regex("\\r?\\n[ \\t]")

internal class CalendarTodo private constructor(
    private val lines: List<String>,
    private val properties: Map<String, Int>,
    private val endIndex: Int,
    val uid: String,
    val fields: SyncFields,
    val created: Long?,
    val modified: Long?,
    val vikunja: Boolean,
) {
    val recurring = "RRULE" in properties
    private val deviceZone = ZoneId.systemDefault()

    fun update(desired: SyncFields, now: Long): String {
        val changes = linkedMapOf<String, String?>()
        if (desired.title != fields.title) changes["SUMMARY"] = "SUMMARY:${escape(desired.title)}"
        if (desired.note != fields.note) changes["DESCRIPTION"] = description(desired.note, vikunja)
        if (desired.due != fields.due) {
            val date = desired.due?.let(LocalDate::parse)
            val start = property("DTSTART")
            val previousDue = property("DUE")?.takeIf { it.second.isNotEmpty() }
            changes["DUE"] = when {
                date == null -> if (vikunja) "DUE:" else null
                start?.second?.length == 8 -> "DUE;VALUE=DATE:${date.format(dayFormat)}"
                else -> {
                    val reference = previousDue ?: start
                    when {
                        reference != null && reference.second.length > 8 -> moveDue(reference, date, deviceZone)
                        vikunja -> "DUE:${utc(date.atStartOfDay(deviceZone).toInstant().toEpochMilli())}"
                        else -> "DUE;VALUE=DATE:${date.format(dayFormat)}"
                    }
                }
            }
            if (date != null) changes["DURATION"] = null
        }
        if ((desired.completed != null) != (fields.completed != null)) {
            changes["STATUS"] = if (desired.completed != null) "STATUS:COMPLETED" else "STATUS:NEEDS-ACTION"
            changes["COMPLETED"] = desired.completed?.let { "COMPLETED:${utc(it)}" }
            if ("PERCENT-COMPLETE" in properties) {
                changes["PERCENT-COMPLETE"] = if (desired.completed != null) "PERCENT-COMPLETE:100" else "PERCENT-COMPLETE:0"
            }
        }
        changes["DTSTAMP"] = "DTSTAMP:${utc(now)}"
        if ("LAST-MODIFIED" in properties) changes["LAST-MODIFIED"] = "LAST-MODIFIED:${utc(now)}"
        val byIndex = properties.mapNotNull { (key, index) ->
            if (key in changes) index to changes.remove(key) else null
        }.toMap()
        return encode(buildList {
            for ((index, line) in lines.withIndex()) {
                if (index in byIndex) byIndex[index]?.let(::add)
                else {
                    if (index == endIndex) addAll(changes.values.filterNotNull())
                    add(line)
                }
            }
        })
    }

    fun sameDocumentAs(other: CalendarTodo) =
        lines.dropWhile { !it.equals("BEGIN:VTODO", true) } == other.lines.dropWhile { !it.equals("BEGIN:VTODO", true) }

    private fun property(name: String) = properties[name]?.let { readProperty(lines[it]) }

    companion object {
        fun create(uid: String, fields: SyncFields, created: Long, now: Long, vikunja: Boolean = false) = encode(buildList {
            addAll(listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Yixin//Android//EN", "BEGIN:VTODO"))
            addAll(listOf("UID:${escape(uid)}", "DTSTAMP:${utc(now)}", "CREATED:${utc(created)}", "SUMMARY:${escape(fields.title)}"))
            if (fields.note.isNotEmpty()) add(description(fields.note, vikunja))
            fields.due?.let { due ->
                val date = LocalDate.parse(due)
                if (vikunja) add("DUE:${utc(date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())}")
                else add("DUE;VALUE=DATE:${date.format(dayFormat)}")
            }
            add(if (fields.completed == null) "STATUS:NEEDS-ACTION" else "STATUS:COMPLETED")
            fields.completed?.let { add("COMPLETED:${utc(it)}") }
            addAll(listOf("END:VTODO", "END:VCALENDAR"))
        })

        // Return null for a mixed-collection event; refuse ambiguous VTODO resources.
        fun parse(body: String, fallbackTime: Long): CalendarTodo? {
            val lines = folded.replace(body.removePrefix("\uFEFF"), "").lineSequence()
                .map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
            require(lines.firstOrNull().equals("BEGIN:VCALENDAR", true) && lines.lastOrNull().equals("END:VCALENDAR", true))
            val stack = mutableListOf<String>()
            val components = mutableListOf<Pair<Map<String, Int>, Int>>()
            var current = mutableMapOf<String, Int>()
            val todoPath = listOf("VCALENDAR", "VTODO")
            for ((index, line) in lines.withIndex()) {
                val (parameters, value) = readProperty(line)
                val key = parameters.substringBefore(';').uppercase(Locale.ROOT)
                when (key) {
                    "BEGIN" -> {
                        stack.add(value.uppercase(Locale.ROOT))
                        if (stack == todoPath) current = mutableMapOf()
                    }
                    "END" -> {
                        if (stack == todoPath) components.add(current to index)
                        require(stack.removeLastOrNull() == value.uppercase(Locale.ROOT))
                    }
                    else -> if (stack == todoPath) current.putIfAbsent(key, index)
                }
            }
            require(stack.isEmpty())
            if (components.isEmpty()) return null
            val (properties, endIndex) = components.singleOrNull { (props, _) -> "RECURRENCE-ID" !in props }
                ?: error("待办缺少唯一的主任务。")
            fun property(name: String) = properties[name]?.let { readProperty(lines[it]) }
            val uid = property("UID")?.second?.let(::unescape)?.takeIf { it.isNotBlank() } ?: error("待办缺少 UID。")
            val title = unescape(property("SUMMARY")?.second.orEmpty()).trim().ifEmpty { "未命名待办" }
            val vikunja = lines.any { it.startsWith("PRODID:", true) && it.contains("Vikunja", true) }
            val description = unescape(property("DESCRIPTION")?.second.orEmpty())
            val note = if (vikunja) description.replace(Regex(" {2,}\\n"), "\n").replace("\\\\", "\\") else description
            val due = property("DUE")?.takeIf { it.second.isNotEmpty() }?.let { deadline ->
                val (header, value) = deadline
                val zoned = value.length > 8 && (value.endsWith("Z") || zoneParameter(header) != null)
                val instant = if (zoned) timestamp(deadline)?.let(Instant::ofEpochMilli) else null
                (instant?.atZone(ZoneId.systemDefault())?.toLocalDate() ?: LocalDate.parse(value.take(8), dayFormat)).toString()
            }
            val created = property("CREATED")?.let(::timestamp)
            val modified = (property("LAST-MODIFIED") ?: property("DTSTAMP"))?.let(::timestamp)
            val completed = property("COMPLETED")
            val isDone = property("STATUS")?.second?.equals("COMPLETED", true) ?: (completed != null)
            val fields = SyncFields(title, note, due, if (isDone) completed?.let(::timestamp) ?: modified ?: fallbackTime else null)
            return CalendarTodo(lines, properties, endIndex, uid, fields, created, modified, vikunja)
        }
    }
}

// Colons inside quoted parameter values are not the property separator.
private fun readProperty(line: String): Pair<String, String> {
    var quoted = false
    for ((index, char) in line.withIndex()) {
        if (char == '"') quoted = !quoted
        if (char == ':' && !quoted) return line.take(index) to line.substring(index + 1)
    }
    error("无效的 iCalendar 属性。")
}

private fun timestamp(property: Pair<String, String>): Long? = runCatching {
    val (header, value) = property
    if (value.length == 8) LocalDate.parse(value, dayFormat).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    else {
        val dateTime = LocalDateTime.parse(value.removeSuffix("Z"), timeFormat)
        val tz = zoneParameter(header)
        val zone = if (value.endsWith("Z") || tz == null) ZoneOffset.UTC else ZoneId.of(tz)
        dateTime.atZone(zone).toInstant().toEpochMilli()
    }
}.getOrNull()?.takeIf { it >= 0 }

private fun zoneParameter(header: String) =
    header.split(';').drop(1).find { it.startsWith("TZID=", true) }?.substringAfter('=')?.trim('"')

private fun moveDue(reference: Pair<String, String>, date: LocalDate, deviceZone: ZoneId): String {
    val (header, value) = reference
    val zone = if (value.endsWith("Z")) ZoneOffset.UTC else zoneParameter(header)?.let { runCatching { ZoneId.of(it) }.getOrNull() }
    if (zone != null) {
        val instant = timestamp(reference)?.let(Instant::ofEpochMilli)
        if (instant != null) {
            val time = instant.atZone(deviceZone).toLocalTime()
            val moved = date.atTime(time).atZone(deviceZone).withZoneSameInstant(zone)
            if (value.endsWith("Z")) return "DUE:${basicTime.format(moved)}"
            return "DUE;TZID=${zoneParameter(header)}:${timeFormat.format(moved)}"
        }
    }
    val parameters = header.substringAfter(';', "")
    return "DUE${if (parameters.isEmpty()) "" else ";$parameters"}:${date.format(dayFormat)}${value.drop(8)}"
}

private fun utc(at: Long) = basicTime.format(Instant.ofEpochMilli(at))

private fun description(note: String, vikunja: Boolean): String {
    if (!vikunja) return "DESCRIPTION:${escape(note)}"
    // Vikunja stores Markdown. Plain line breaks otherwise become a space during its round trip.
    val lines = note.replace("\r\n", "\n").replace("\r", "\n").split('\n')
    val markdown = lines.mapIndexed { index, line ->
        val text = line.replace("\\", "\\\\")
        if (line.isNotBlank() && lines.getOrNull(index + 1)?.isNotBlank() == true && !text.endsWith("  ")) text + "  " else text
    }.joinToString("\n")
    return "DESCRIPTION:${escape(markdown)}"
}

private fun escape(value: String) = value.replace("\\", "\\\\").replace("\r\n", "\n").replace("\r", "\n")
    .replace("\n", "\\n").replace(";", "\\;").replace(",", "\\,")

private fun unescape(value: String) = buildString {
    var index = 0
    while (index < value.length) {
        val char = value[index++]
        if (char != '\\' || index == value.length) append(char)
        else when (val escaped = value[index++]) {
            'n', 'N' -> append('\n')
            '\\', ';', ',' -> append(escaped)
            else -> append('\\').append(escaped)
        }
    }
}

private fun encode(lines: List<String>) = buildString {
    for (line in lines) {
        var bytes = 0
        var offset = 0
        while (offset < line.length) {
            val cp = line.codePointAt(offset)
            val width = when {
                cp <= 0x7f -> 1
                cp <= 0x7ff -> 2
                cp <= 0xffff -> 3
                else -> 4
            }
            if (bytes + width > 75) {
                append("\r\n ")
                bytes = 1
            }
            appendCodePoint(cp)
            bytes += width
            offset += Character.charCount(cp)
        }
        append("\r\n")
    }
}
