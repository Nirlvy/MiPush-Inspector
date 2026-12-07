package dev.nirlvy.mipush

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class AppRecord(
    val pkg: String, val label: String, val components: List<String>, val finding: Finding
)
data class Scan(val apps: List<AppRecord>, val framework: String, val root: String)
internal data class Target(val pkg: String, val uid: Int, val storage: String)
internal data class ProbeResult(val observations: Map<String, Finding>, val status: String)

@Suppress("DEPRECATION")
suspend fun scan(context: Context): Scan = withContext(Dispatchers.IO) {
    val pm = context.packageManager
    val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
        PackageManager.GET_RECEIVERS or PackageManager.MATCH_DISABLED_COMPONENTS
    val packages = pm.getInstalledPackages(flags)
    val targets = packages.mapNotNull { info ->
        val app = info.applicationInfo ?: return@mapNotNull null
        val pkg = info.packageName
        val user = app.uid / 100000
        val storage = when (app.dataDir) {
            "/data/user/$user/$pkg" -> "CE"
            "/data/data/$pkg" -> if (user == 0) "CE" else return@mapNotNull null
            "/data/user_de/$user/$pkg" -> "DE"
            else -> return@mapNotNull null
        }
        Target(pkg, app.uid, storage)
    }
    val (observations, root) = checkTargets(targets) { batch, global ->
        probe(context.applicationInfo.sourceDir, batch, global)
    }
    val supported = targets.mapTo(hashSetOf()) { it.pkg }
    val apps = packages.map { info ->
        val pkg = info.packageName
        val names = buildList {
            info.activities?.forEach { add(it.name) }
            info.services?.forEach { add(it.name) }
            info.receivers?.forEach { add(it.name) }
        }
        AppRecord(pkg, info.applicationInfo?.loadLabel(pm)?.toString() ?: pkg,
            names.filter { it in sdkComponents }.distinct().sorted(),
            observations[pkg] ?: if (pkg in supported) Finding.NO_ROOT else Finding.UNSUPPORTED_PATH)
    }.sortedWith(compareBy({ it.finding.registration.ordinal }, { it.label }, { it.pkg }))
    Scan(apps, frameworkSummary(packages.find { it.packageName == XMSF }), root)
}

private fun frameworkSummary(info: PackageInfo?): String {
    if (info == null) return "当前用户未发现 $XMSF"
    val app = info.applicationInfo ?: return "$XMSF · 应用信息不可读取"
    val system = app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    val services = info.services.orEmpty().map { it.name }.filter { it in frameworkServices }
    return listOf(
        "$XMSF · ${info.versionName ?: "版本未知"}",
        (if (system) "系统包" else "非系统包") + " · " + (if (app.enabled) "应用已启用" else "应用已停用"),
        if (services.isEmpty()) "未发现已知推送服务声明" else "服务声明 · " + services.joinToString()
    ).joinToString("\n")
}

// Some su implementations inherit Android's per-app data-directory view even with UID 0.
// Only a missing top-level app directory warrants another lookup in su's global view.
internal fun checkTargets(targets: List<Target>, read: (List<Target>, Boolean) -> ProbeResult): ProbeResult {
    if (targets.isEmpty()) return ProbeResult(emptyMap(), "没有可检查的标准数据目录")
    val initial = read(targets, false)
    val hidden = targets.filter { initial.observations[it.pkg] == Finding.DIRECTORY_MISSING }
    if (hidden.isEmpty()) return initial
    val retry = read(hidden, true)
    val recovered = retry.observations.values.count { it.registration != Registration.UNREADABLE }
    val note = if (retry.observations.isEmpty()) "全局视图复查未取得结果"
        else "全局视图复查 ${retry.observations.size}/${hidden.size} 个，新增可判定 $recovered 个"
    return ProbeResult(initial.observations + retry.observations, "${initial.status} · $note")
}

private fun probe(apk: String, targets: List<Target>, global: Boolean): ProbeResult {
    val quotedApk = "'" + apk.replace("'", "'\\''") + "'"
    val command = "CLASSPATH=$quotedApk exec /system/bin/app_process /system/bin dev.nirlvy.mipush.RootProbe"
    val process = try {
        val args = if (global) listOf("su", "--mount-master", "-c", command) else listOf("su", "-c", command)
        ProcessBuilder(args).redirectError(File("/dev/null")).start()
    } catch (_: IOException) {
        return ProbeResult(emptyMap(), "无法启动 su")
    }
    val results = ConcurrentHashMap<String, Finding>()
    val expected = targets.mapTo(hashSetOf()) { it.pkg }
    val ready = java.util.concurrent.atomic.AtomicBoolean(false)
    // Drain stdout while sending input so neither pipe can fill and block the other.
    val reader = thread(isDaemon = true, name = "mipush-results") {
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (line == "READY") ready.set(true)
                    else if (ready.get()) {
                        val fields = line.split('\t')
                        if (fields.size == 2 && fields[0] in expected) {
                            Finding.entries.find { it.name == fields[1] }?.let { results[fields[0]] = it }
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // Missing responses remain unreadable.
        }
    }
    thread(isDaemon = true, name = "mipush-requests") {
        try {
            process.outputStream.bufferedWriter().use { writer ->
                for (target in targets) {
                    writer.write("${target.pkg}\t${target.uid}\t${target.storage}\n")
                }
            }
        } catch (_: IOException) {
            // su may exit before consuming the request if the user denies access.
        }
    }
    val finished = try {
        process.waitFor(90, TimeUnit.SECONDS)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
    reader.join(2000)
    val status = when {
        !finished -> "Root 检查超时"
        !ready.get() -> "未获 Root 或助手启动失败"
        results.size != targets.size || process.exitValue() != 0 -> "Root 检查部分完成"
        else -> "Root 已授权"
    }
    return ProbeResult(results.toMap(), status)
}
