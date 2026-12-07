package dev.nirlvy.mipush

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

enum class ScanPhase { IDLE, INVENTORY, PROBING, READY }

class InspectorModel internal constructor(
    private val inventory: suspend () -> Pair<Scan, List<Target>>,
    private val complete: suspend (Scan, List<Target>) -> Scan,
    private val clear: suspend (AppRecord, Boolean) -> ClearActionResult,
    private val globalTest: suspend (FrameworkInfo) -> DiagnosticReport,
    private val appTest: suspend (AppRecord, FrameworkInfo) -> DiagnosticReport,
    scope: CoroutineScope? = null
) : ViewModel() {
    constructor(application: Application) : this(
        inventory = { scanInventory(application) },
        complete = { scan, targets -> completeScan(application, scan, targets) },
        clear = { app, forceStop -> clearRegistration(application, app.pkg, app.uid, forceStop) },
        globalTest = { framework -> runGlobalPushTest(application, framework) },
        appTest = { app, framework -> runAppPushTest(application, app, framework) }
    )

    private val workScope = scope ?: viewModelScope
    private var scanGeneration = 0L
    private val newerObservations = mutableMapOf<Pair<String, Int>, Observation>()

    var snapshot by mutableStateOf<Scan?>(null)
        private set
    var phase by mutableStateOf(ScanPhase.IDLE)
        private set
    val busy: Boolean get() = phase == ScanPhase.INVENTORY || phase == ScanPhase.PROBING
    var error by mutableStateOf<String?>(null)
        private set
    var actionBusy by mutableStateOf(false)
        private set
    var globalReport by mutableStateOf<DiagnosticReport?>(null)
        private set
    var appReports by mutableStateOf<Map<String, DiagnosticReport>>(emptyMap())
        private set
    var clearFeedback by mutableStateOf<Map<String, ClearActionResult>>(emptyMap())
        private set

    init { refresh() }

    fun refresh() {
        if (busy || actionBusy) return
        val generation = ++scanGeneration
        phase = ScanPhase.INVENTORY
        error = null
        workScope.launch {
            try {
                val (scan, targets) = inventory()
                snapshot = preserveNewerObservations(scan, generation)
                phase = ScanPhase.PROBING
                snapshot = preserveNewerObservations(complete(scan, targets), generation)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = if (phase == ScanPhase.INVENTORY) "无法完成应用枚举，请重试。" else "无法完成注册记录检查，请重试。"
                if (phase == ScanPhase.PROBING) {
                    snapshot = snapshot?.let { scan ->
                        val apps = scan.apps.map { app ->
                            if (app.pending) app.copy(observation = Observation(Finding.ACCESS), pending = false) else app
                        }
                        scan.copy(apps = apps.sortedWith(appOrder), root = "Root 检查未完成")
                    }
                }
            } finally {
                newerObservations.clear()
                phase = if (snapshot == null) ScanPhase.IDLE else ScanPhase.READY
            }
        }
    }

    private fun preserveNewerObservations(scan: Scan, generation: Long): Scan {
        if (generation == scanGeneration) return scan
        // A scan started before the clear can still supply results for the other packages.
        return scan.copy(apps = scan.apps.map { app ->
            val updated = newerObservations[app.pkg to app.uid]
            if (updated == null) app else app.copy(observation = updated, pending = false)
        }.sortedWith(appOrder))
    }

    fun clearAppRegistration(app: AppRecord, forceStop: Boolean) = launchAction {
        val result = try {
            clear(app, forceStop)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            ClearActionResult(ClearStatus.UNKNOWN, 0, "无法确认清除结果，请刷新后查看注册状态。", null)
        }
        result.updatedObservation?.let { observation ->
            scanGeneration++
            if (busy) newerObservations[app.pkg to app.uid] = observation
            snapshot = snapshot?.let { scan ->
                scan.copy(apps = scan.apps.map { row ->
                    if (row.pkg == app.pkg && row.uid == app.uid) row.copy(observation = observation, pending = false)
                    else row
                }.sortedWith(appOrder))
            }
        }
        clearFeedback = clearFeedback + (app.pkg to result)
    }

    fun runGlobalTest() {
        val framework = snapshot?.framework ?: return
        launchAction { globalReport = diagnosticReport("当前 Android 用户") { globalTest(framework) } }
    }

    fun runAppTest(app: AppRecord) {
        val framework = snapshot?.framework ?: return
        launchAction {
            appReports = appReports + (app.pkg to diagnosticReport(app.label) { appTest(app, framework) })
        }
    }

    private fun launchAction(action: suspend () -> Unit) {
        if (actionBusy) return
        actionBusy = true
        workScope.launch {
            try {
                action()
            } finally {
                actionBusy = false
            }
        }
    }

    private suspend fun diagnosticReport(subtitle: String, test: suspend () -> DiagnosticReport): DiagnosticReport =
        try {
            test()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            DiagnosticReport("推送诊断", subtitle,
                listOf(DiagnosticStep("诊断未完成", "无法完成本机检查，请重试。", StepStatus.WARN)), DIAGNOSTIC_NOTE)
        }
}
