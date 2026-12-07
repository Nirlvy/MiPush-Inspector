package dev.nirlvy.mipush

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectorModelTest {
    private val framework = FrameworkInfo(false, null, false, false, emptyList(), "")
    private val target = Target("dev.test", 10001, "CE")
    private val other = Target("dev.other", 10002, "CE")
    private val app = AppRecord(target.pkg, "Test", target.uid, 0, target.storage, emptyList(),
        Observation(Finding.NO_ROOT), pending = true)
    private val otherApp = app.copy(pkg = other.pkg, uid = other.uid)
    private val inventory = Scan(listOf(app, otherApp), framework, "正在检查 Root", 1)
    private val history = Observation(Finding.VALID, 42L)
    private val completed = inventory.copy(apps = inventory.apps.map { it.copy(observation = history, pending = false) })
    private val cleared = Observation(Finding.MISSING)
    private val frameworkReport = DiagnosticReport("框架诊断", "当前用户", emptyList(), "")

    private fun model(
        scope: CoroutineScope,
        inventory: suspend () -> Pair<Scan, List<Target>> = { this.inventory to listOf(target, other) },
        complete: suspend (Scan, List<Target>) -> Scan = { _, _ -> completed }
    ) = InspectorModel(
        inventory = inventory, complete = complete,
        clear = { _, _ -> ClearActionResult(ClearStatus.CLEARED, 1, "已清除", cleared) },
        frameworkCheck = { frameworkReport },
        appChannelCheck = { row, _ ->
            DiagnosticReport("通道诊断", row.label,
                listOf(DiagnosticStep("本地注册记录", row.finding.registration.label, StepStatus.INFO)), "")
        },
        localNotificationTest = { DiagnosticStep("本机通知栏测试", "已提交通知，请查看通知栏", StepStatus.PASS) },
        scope = scope
    )

    @Test fun coldStartAutomaticallyScansOnce() = runBlocking {
        var inventories = 0
        var completions = 0
        val model = model(this, inventory = {
            inventories++
            inventory to listOf(target, other)
        }, complete = { scan, targets ->
            assertEquals(inventory, scan)
            assertEquals(listOf(target, other), targets)
            completions++
            completed
        })
        assertEquals(ScanPhase.INVENTORY, model.phase)
        yield()
        assertEquals(ScanPhase.READY, model.phase)
        assertEquals(completed, model.snapshot)
        assertEquals(1, inventories)
        assertEquals(1, completions)
    }

    @Test fun refreshIsDeduplicatedDuringBothPhases() = runBlocking {
        val enumerate = CompletableDeferred<Unit>()
        val probe = CompletableDeferred<Unit>()
        var inventories = 0
        val model = model(this, inventory = {
            inventories++
            enumerate.await()
            inventory to listOf(target, other)
        }, complete = { _, _ ->
            probe.await()
            completed
        })
        repeat(3) { model.refresh() }
        enumerate.complete(Unit)
        yield()
        assertEquals(ScanPhase.PROBING, model.phase)
        assertTrue(model.snapshot!!.apps.all { it.pending })
        repeat(3) { model.refresh() }
        probe.complete(Unit)
        yield()
        assertEquals(1, inventories)
        assertFalse(model.busy)
        model.refresh()
        yield()
        assertEquals(2, inventories)
    }

    @Test fun staleProbeCannotOverwriteANewerClearObservation() = runBlocking {
        val probe = CompletableDeferred<Scan>()
        val model = model(this, complete = { _, _ -> probe.await() })
        yield()
        assertEquals(ScanPhase.PROBING, model.phase)
        model.clearAppRegistration(app, forceStop = true)
        yield()
        assertEquals(cleared, model.snapshot!!.apps.single { it.pkg == app.pkg }.observation)
        probe.complete(completed)
        yield()
        val rows = model.snapshot!!.apps
        assertEquals(ScanPhase.READY, model.phase)
        assertEquals(cleared, rows.single { it.pkg == app.pkg }.observation)
        assertEquals(history, rows.single { it.pkg == other.pkg }.observation)
        assertTrue(rows.none { it.pending })
        assertEquals(listOf(other.pkg, app.pkg), rows.map { it.pkg })
    }

    @Test fun diagnosticsAreInvalidatedAfterClearAndRefresh() = runBlocking {
        val model = model(this)
        yield()
        model.runFrameworkCheck()
        yield()
        model.runAppChannelCheck(app)
        yield()
        model.runAppChannelCheck(otherApp)
        yield()
        assertEquals(frameworkReport, model.globalReport)
        assertEquals("曾注册", model.appReports.getValue(app.pkg).steps.single().detail)
        assertEquals(setOf(app.pkg, other.pkg), model.appReports.keys)
        assertNull(model.localNotificationResult)

        model.clearAppRegistration(app, forceStop = true)
        yield()
        assertEquals(setOf(other.pkg), model.appReports.keys)
        assertEquals(cleared, model.snapshot!!.apps.single { it.pkg == app.pkg }.observation)
        model.runAppChannelCheck(app)
        yield()
        assertEquals("未发现", model.appReports.getValue(app.pkg).steps.single().detail)

        model.refresh()
        yield()
        assertTrue(model.appReports.isEmpty())
        assertNull(model.globalReport)
    }
}
