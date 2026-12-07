package dev.nirlvy.mipush

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")

fun parseScanLine(line: String, expectedPackages: Set<String>): Pair<String, Observation>? {
    val fields = line.split('\t')
    if (fields.size !in 2..3 || fields[0] !in expectedPackages) return null
    val finding = Finding.entries.find { it.name == fields[1] } ?: return null
    val modified = if (finding.registration == Registration.HISTORY) {
        fields.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0L }
    } else null
    return fields[0] to Observation(finding, modified)
}

enum class ClearStatus {
    CLEARED, ALREADY_ABSENT, PARTIAL, DIRECTORY_MISSING, DENIED, OWNER_MISMATCH, UNSAFE_TYPE,
    FORBIDDEN, ACCESS, UNKNOWN
}

data class ClearResponse(val pkg: String, val status: ClearStatus, val removedCount: Int, val detail: String = "")

fun parseClearLine(line: String, expectedPkg: String): ClearResponse? {
    val fields = line.split('\t')
    if (fields.size !in 3..4 || fields[0] != expectedPkg) return null
    val status = ClearStatus.entries.find { it.name == fields[1] } ?: return null
    val removed = fields[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    return ClearResponse(expectedPkg, status, removed, fields.getOrElse(3) { "" })
}

data class FormattedTime(val full: String, val compact: String, val relative: String)

private val fullTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
private val shortTime = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)
private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)

fun formatPrefsTimestamp(
    epochMillis: Long?,
    zoneId: ZoneId = ZoneId.systemDefault(),
    nowMillis: Long = System.currentTimeMillis()
): FormattedTime? {
    if (epochMillis == null) return null
    val modifiedInstant = Instant.ofEpochMilli(epochMillis)
    val now = Instant.ofEpochMilli(nowMillis)
    val modified = modifiedInstant.atZone(zoneId)
    val minutes = if (modifiedInstant <= now) Duration.between(modifiedInstant, now).toMinutes() else -1L
    val days = minutes / 1_440L
    val relative = when {
        minutes < 0 -> ""
        minutes == 0L -> "刚刚"
        minutes < 60 -> "$minutes 分钟前"
        minutes < 1_440 -> "${minutes / 60} 小时前"
        days < 30 -> "$days 天前"
        days < 365 -> "${days / 30} 个月前"
        else -> "${days / 365} 年前"
    }
    return FormattedTime(
        modified.format(fullTime),
        modified.format(if (modified.year == now.atZone(zoneId).year) shortTime else date),
        relative
    )
}

enum class ServiceState { OBSERVED, NOT_OBSERVED, UNAVAILABLE }

enum class AppOpsMode { ALLOW, IGNORE, DENY, DEFAULT, NO_OPS, UNAVAILABLE }

fun parseAppOpsMode(output: String, expectedOp: String): AppOpsMode {
    val opPrefix = "$expectedOp:"
    val uidPrefix = "Uid mode:"
    val defaultPrefix = "Default mode:"
    var uidMode: AppOpsMode? = null
    var packageMode: AppOpsMode? = null
    var sawDefault = false
    var noOps = false
    for (raw in output.lineSequence()) {
        val line = raw.trim()
        if (line.contains("permission denial", ignoreCase = true) ||
            line.contains("permission denied", ignoreCase = true) ||
            line.contains("unknown op", ignoreCase = true) ||
            line.startsWith("Error:", ignoreCase = true) ||
            line.contains("SecurityException")
        ) return AppOpsMode.UNAVAILABLE

        when {
            line.startsWith(opPrefix) ->
                packageMode = parseModeToken(line.removePrefix(opPrefix)) ?: return AppOpsMode.UNAVAILABLE
            line.startsWith(uidPrefix) -> {
                val uidRow = line.removePrefix(uidPrefix).trimStart()
                // Android also prints "Uid mode: <operation>: <mode>".
                if (':' in modeToken(uidRow) && !uidRow.startsWith(opPrefix)) continue
                uidMode = parseModeToken(uidRow.removePrefix(opPrefix)) ?: return AppOpsMode.UNAVAILABLE
            }
            line.startsWith(defaultPrefix) -> {
                if (parseModeToken(line.removePrefix(defaultPrefix)) != null) sawDefault = true
            }
            line.equals("No operations.", ignoreCase = true) -> noOps = true
        }
    }
    return when {
        uidMode != null && uidMode != AppOpsMode.DEFAULT -> uidMode
        packageMode != null && packageMode != AppOpsMode.DEFAULT -> packageMode
        uidMode == AppOpsMode.DEFAULT || packageMode == AppOpsMode.DEFAULT -> AppOpsMode.DEFAULT
        noOps -> AppOpsMode.NO_OPS
        sawDefault -> AppOpsMode.DEFAULT
        else -> AppOpsMode.UNAVAILABLE
    }
}

private fun modeToken(value: String): String = value.trimStart().takeWhile { it != ';' && !it.isWhitespace() }

private fun parseModeToken(value: String): AppOpsMode? =
    when (modeToken(value)) {
        "allow" -> AppOpsMode.ALLOW
        "ignore" -> AppOpsMode.IGNORE
        "deny" -> AppOpsMode.DENY
        "default" -> AppOpsMode.DEFAULT
        else -> null
    }

enum class StandbyBucket(val label: String) {
    EXEMPTED("豁免 (5)"), ACTIVE("活跃 (10)"), WORKING_SET("工作集 (20)"),
    FREQUENT("常用 (30)"), RARE("很少使用 (40)"), RESTRICTED("受限 (45)"), NEVER("从未使用 (50)")
}

fun parseStandbyBucket(output: String): StandbyBucket? = when (output.trim().toIntOrNull()) {
    5 -> StandbyBucket.EXEMPTED
    10 -> StandbyBucket.ACTIVE
    20 -> StandbyBucket.WORKING_SET
    30 -> StandbyBucket.FREQUENT
    40 -> StandbyBucket.RARE
    45 -> StandbyBucket.RESTRICTED
    50 -> StandbyBucket.NEVER
    else -> null
}

private const val SERVICE_DUMP_HEADER = "ACTIVITY MANAGER SERVICES"
private val userSection = Regex("User (\\d+) (.+):")
private val serviceRecord = Regex("(?:\\*\\s+)?ServiceRecord\\{\\S+\\s+u(\\d+)\\s+([^/\\s}]+)/([^\\s}]+)[^}]*\\}")

fun parseXmsfServiceDump(output: String, userId: Int): ServiceState {
    if (output.contains("permission denial", ignoreCase = true) ||
        output.contains("permission denied", ignoreCase = true)
    ) return ServiceState.UNAVAILABLE

    var sawHeader = false
    var sawUser = false
    var sawRecord = false
    var empty = false
    var activeUser: Int? = null
    var sectionIndent = 0
    for (raw in output.lineSequence()) {
        val line = raw.trim()
        if (line == SERVICE_DUMP_HEADER || line.startsWith("$SERVICE_DUMP_HEADER (")) sawHeader = true
        if (!sawHeader) continue
        if (line == "(nothing)") empty = true
        if ("ServiceRecord{" in line) sawRecord = true

        val user = userSection.matchEntire(line)
        val indent = raw.indexOfFirst { !it.isWhitespace() }
        if (user != null) {
            sawUser = true
            activeUser = user.groupValues[1].toIntOrNull().takeIf { user.groupValues[2] == "active services" }
            sectionIndent = indent
        } else if (line.endsWith("services:", ignoreCase = true) || (line.endsWith(':') && indent <= sectionIndent)) {
            activeUser = null
        } else if (activeUser == userId) {
            val record = serviceRecord.matchAt(line, 0) ?: continue
            val (recordUser, pkg, name) = record.destructured
            val className = if (name.startsWith('.')) pkg + name else name
            if (recordUser.toIntOrNull() == userId && pkg == XMSF && className in frameworkServices) {
                return ServiceState.OBSERVED
            }
        }
    }
    return if (empty || (sawUser && sawRecord)) ServiceState.NOT_OBSERVED else ServiceState.UNAVAILABLE
}
