package dev.nirlvy.mipush

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

data class FrameworkInfo(
    val installed: Boolean,
    val versionName: String?,
    val isSystemApp: Boolean,
    val enabled: Boolean,
    val services: List<String>,
    val summary: String
)

data class AppRecord(
    val pkg: String,
    val label: String,
    val uid: Int,
    val lastUpdateTime: Long,
    val storage: String?,
    val components: List<String>,
    val observation: Observation,
    val pending: Boolean = false
) {
    val finding: Finding get() = observation.finding
    val prefsModifiedAtMillis: Long? get() = observation.prefsModifiedAtMillis
}

data class Scan(
    val apps: List<AppRecord>,
    val framework: FrameworkInfo,
    val root: String,
    val scannedAtMillis: Long = System.currentTimeMillis()
)

internal data class Target(val pkg: String, val uid: Int, val storage: String)
internal data class ProbeResult(
    val observations: Map<String, Observation>,
    val status: String,
    val completed: Boolean = true
)

internal val appOrder = compareBy<AppRecord>({ it.finding.registration.ordinal }, { it.label }, { it.pkg })

private fun resolveTarget(info: PackageInfo): Target? {
    val app = info.applicationInfo ?: return null
    val pkg = info.packageName
    val user = app.uid / 100000
    val storage = when (app.dataDir) {
        "/data/user/$user/$pkg" -> "CE"
        "/data/data/$pkg" -> if (user == 0) "CE" else return null
        "/data/user_de/$user/$pkg" -> "DE"
        else -> return null
    }
    return Target(pkg, app.uid, storage)
}

@Suppress("DEPRECATION")
internal suspend fun scanInventory(context: Context): Pair<Scan, List<Target>> = withContext(Dispatchers.IO) {
    val pm = context.packageManager
    val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
        PackageManager.GET_RECEIVERS or PackageManager.MATCH_DISABLED_COMPONENTS
    val packages = pm.getInstalledPackages(flags)
    val targets = packages.mapNotNull(::resolveTarget).associateBy { it.pkg }
    val apps = packages.map { info ->
        val pkg = info.packageName
        val app = info.applicationInfo
        val target = targets[pkg]
        val names = buildList {
            info.activities?.forEach { add(it.name) }
            info.services?.forEach { add(it.name) }
            info.receivers?.forEach { add(it.name) }
        }
        AppRecord(
            pkg, app?.loadLabel(pm)?.toString() ?: pkg, app?.uid ?: -1, info.lastUpdateTime,
            target?.storage, names.filter { it in sdkComponents }.distinct().sorted(),
            Observation(if (target == null) Finding.UNSUPPORTED_PATH else Finding.NO_ROOT),
            pending = target != null
        )
    }.sortedWith(appOrder)
    Scan(apps, frameworkInfo(packages.find { it.packageName == XMSF }), "正在检查 Root") to targets.values.toList()
}

internal suspend fun completeScan(context: Context, inventory: Scan, targets: List<Target>): Scan =
    withContext(Dispatchers.IO) {
        val (observations, root) = checkTargets(targets) { batch, global ->
            probe(context.applicationInfo.sourceDir, batch, global)
        }
        val apps = inventory.apps.map { app ->
            app.copy(observation = observations[app.pkg] ?: app.observation, pending = false)
        }.sortedWith(appOrder)
        inventory.copy(apps = apps, root = root, scannedAtMillis = System.currentTimeMillis())
    }

private fun frameworkInfo(info: PackageInfo?): FrameworkInfo {
    if (info == null) return FrameworkInfo(false, null, false, false, emptyList(), "当前用户未发现 $XMSF")
    val app = info.applicationInfo
    val system = app != null &&
        app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    val enabled = app?.enabled == true
    val services = info.services.orEmpty().map { it.name }.filter { it in frameworkServices }
    val summary = if (app == null) "$XMSF · 应用信息不可读取" else listOf(
        "$XMSF · ${info.versionName ?: "版本未知"}",
        (if (system) "系统包" else "非系统包") + " · " + (if (enabled) "应用已启用" else "应用已停用"),
        if (services.isEmpty()) "未发现已知推送服务声明" else "服务声明 · " + services.joinToString()
    ).joinToString("\n")
    return FrameworkInfo(true, info.versionName, system, enabled, services, summary)
}

// Retry only top-level directories hidden from su's initial mount view.
internal fun checkTargets(targets: List<Target>, read: (List<Target>, Boolean) -> ProbeResult): ProbeResult {
    if (targets.isEmpty()) return ProbeResult(emptyMap(), "没有可检查的标准数据目录")
    val initial = read(targets, false)
    val hidden = targets.filter { initial.observations[it.pkg]?.finding == Finding.DIRECTORY_MISSING }
    if (hidden.isEmpty()) return initial
    val retry = read(hidden, true)
    val recovered = retry.observations.values.count { it.finding.registration != Registration.UNREADABLE }
    val note = if (retry.observations.isEmpty()) "全局视图复查未取得结果"
        else "全局视图复查 ${retry.observations.size}/${hidden.size} 个，新增可判定 $recovered 个"
    return ProbeResult(initial.observations + retry.observations, "${initial.status} · $note",
        initial.completed && retry.completed)
}

private fun probe(apk: String, targets: List<Target>, global: Boolean): ProbeResult {
    val results = ConcurrentHashMap<String, Observation>()
    val expected = targets.mapTo(hashSetOf()) { it.pkg }
    val run = runProbe(apk, targets, global) { line ->
        parseScanLine(line, expected)?.let { (pkg, observation) -> results[pkg] = observation }
    } ?: return ProbeResult(emptyMap(), "无法启动 su", completed = false)
    val received = results.toMap()
    val status = when {
        run.exitCode == null -> "Root 检查超时"
        !run.ready -> "未获 Root 或助手启动失败"
        received.size != targets.size || run.exitCode != 0 -> "Root 检查部分完成"
        else -> "Root 已授权"
    }
    // Missing replies in a retry leave the first pass's evidence intact.
    val observations = if (!global && run.ready) {
        expected.associateWith { received[it] ?: Observation(Finding.ACCESS) }
    } else received
    return ProbeResult(observations, status, run.ready && run.exitCode == 0 && received.size == targets.size)
}

private data class ProbeRun(val ready: Boolean, val exitCode: Int?)

private fun runProbe(
    apk: String, targets: List<Target>, global: Boolean, clear: Boolean = false, accept: (String) -> Unit
): ProbeRun? {
    val quotedApk = "'" + apk.replace("'", "'\\''") + "'"
    val helper = "CLASSPATH=$quotedApk exec /system/bin/app_process /system/bin dev.nirlvy.mipush.RootProbe"
    val command = if (clear) "$helper clear" else helper
    val args = if (global) listOf("su", "--mount-master", "-c", command) else listOf("su", "-c", command)
    val process = try {
        ProcessBuilder(args).redirectError(File("/dev/null")).start()
    } catch (_: IOException) {
        return null
    }
    val ready = AtomicBoolean(false)
    // Drain stdout while sending input so neither pipe can fill and block the other.
    val reader = thread(isDaemon = true, name = "mipush-results") {
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (line == "READY") ready.set(true)
                    else if (ready.get()) accept(line)
                }
            }
        } catch (_: IOException) {
            // Keep replies already received.
        }
    }
    thread(isDaemon = true, name = "mipush-requests") {
        try {
            process.outputStream.bufferedWriter().use { writer ->
                for (target in targets) writer.write("${target.pkg}\t${target.uid}\t${target.storage}\n")
            }
        } catch (_: IOException) {
            // su may exit before consuming requests when access is denied.
        }
    }
    val finished = try {
        process.waitFor(if (clear) 30 else 90, TimeUnit.SECONDS)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
    reader.join(2000)
    return ProbeRun(ready.get(), if (finished) process.exitValue() else null)
}

@Suppress("DEPRECATION")
internal fun currentPackage(context: Context, pkg: String): PackageInfo? = try {
    context.packageManager.getPackageInfo(pkg, 0)
} catch (_: PackageManager.NameNotFoundException) {
    null
}

suspend fun reprobePackage(context: Context, pkg: String): Observation = withContext(Dispatchers.IO) {
    val target = currentPackage(context, pkg)?.let(::resolveTarget)
        ?: return@withContext Observation(Finding.UNSUPPORTED_PATH)
    checkTargets(listOf(target)) { batch, global -> probe(context.applicationInfo.sourceDir, batch, global) }
        .observations[pkg] ?: Observation(Finding.NO_ROOT)
}

data class ClearActionResult(
    val status: ClearStatus,
    val removedCount: Int,
    val message: String,
    val updatedObservation: Observation?
)

suspend fun clearRegistration(
    context: Context, pkg: String, expectedUid: Int, forceStop: Boolean
): ClearActionResult = withContext(Dispatchers.IO) {
    if (pkg == XMSF || pkg == context.packageName) {
        return@withContext ClearActionResult(ClearStatus.FORBIDDEN, 0, "此应用不支持清除注册状态。", null)
    }
    val info = currentPackage(context, pkg)
        ?: return@withContext ClearActionResult(ClearStatus.ACCESS, 0, "应用已卸载或不可访问。", null)
    if (info.applicationInfo?.uid != expectedUid) {
        return@withContext ClearActionResult(ClearStatus.OWNER_MISMATCH, 0, "应用 UID 已变化，请刷新后重试。", null)
    }
    val target = resolveTarget(info)
        ?: return@withContext ClearActionResult(ClearStatus.ACCESS, 0, "应用的默认数据目录不受支持。", null)
    val apk = context.applicationInfo.sourceDir
    val outcome = runClearPipeline(
        forceStop = forceStop,
        stop = { forceStopApp(target) },
        clear = { global -> probeClear(apk, target, global) },
        reprobe = { reprobePackage(context, pkg) }
    )
    if (outcome.abortedOnForceStop) {
        return@withContext ClearActionResult(ClearStatus.ACCESS, 0, "强行停止应用失败，清除操作已取消。", null)
    }
    val result = outcome.response
    val observation = outcome.observation
    val summary = when (result.status) {
        ClearStatus.CLEARED -> "已删除 ${result.removedCount} 个注册文件。"
        ClearStatus.ALREADY_ABSENT -> "注册文件已不存在。"
        ClearStatus.PARTIAL -> "仅删除了 ${result.removedCount} 个注册文件，清除未完成。"
        ClearStatus.DIRECTORY_MISSING -> "Root 视图内找不到应用数据目录。"
        ClearStatus.DENIED -> "系统拒绝访问或删除注册文件。"
        ClearStatus.OWNER_MISMATCH -> "目录或文件属主与应用 UID 不一致。"
        ClearStatus.UNSAFE_TYPE -> "发现符号链接、异常文件类型或多重硬链接，清除已取消。"
        ClearStatus.FORBIDDEN -> "此应用不支持清除注册状态。"
        ClearStatus.ACCESS -> "无法访问或删除注册文件。"
        ClearStatus.UNKNOWN -> "未取得清除结果，请以复查状态为准。"
    }
    ClearActionResult(result.status, result.removedCount, summary, observation)
}

internal data class ClearPipelineOutcome(
    val response: ClearResponse,
    val observation: Observation?,
    val abortedOnForceStop: Boolean = false
)

internal suspend fun runClearPipeline(
    forceStop: Boolean,
    stop: () -> Boolean,
    clear: (Boolean) -> ClearResponse,
    reprobe: suspend () -> Observation
): ClearPipelineOutcome {
    coroutineContext.ensureActive()
    if (forceStop && !stop()) {
        return ClearPipelineOutcome(ClearResponse("", ClearStatus.ACCESS, 0), null, abortedOnForceStop = true)
    }
    coroutineContext.ensureActive()
    var observation: Observation? = null
    val result = try {
        val first = clear(false)
        if (first.status == ClearStatus.DIRECTORY_MISSING) {
            coroutineContext.ensureActive()
            clear(true)
        } else first
    } finally {
        observation = withContext(NonCancellable) { reprobe() }
    }
    return ClearPipelineOutcome(result, observation)
}

private fun forceStopApp(target: Target): Boolean {
    val process = try {
        ProcessBuilder("su", "-c", "am force-stop --user ${target.uid / 100000} ${target.pkg}")
            .redirectOutput(File("/dev/null")).redirectError(File("/dev/null")).start()
    } catch (_: IOException) {
        return false
    }
    return try {
        process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

private fun probeClear(apk: String, target: Target, global: Boolean): ClearResponse {
    val response = AtomicReference<ClearResponse>()
    val run = runProbe(apk, listOf(target), global, clear = true) { line ->
        parseClearLine(line, target.pkg)?.let { response.compareAndSet(null, it) }
    }
    if (run?.ready == true && run.exitCode == 0) response.get()?.let { return it }
    return ClearResponse(target.pkg, ClearStatus.UNKNOWN, 0)
}
