package dev.nirlvy.mipush

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibilityTest {
    private fun targets(vararg names: String) = names.mapIndexed { index, pkg -> Target(pkg, 10010 + index, "CE") }

    @Test fun retryOnlyInvisibleDirectoriesAndKeepTheFirstPass() {
        val apps = targets("visible", "hidden", "denied", "still.hidden")
        val first = mapOf("visible" to Finding.INVALID, "hidden" to Finding.DIRECTORY_MISSING,
            "denied" to Finding.DENIED, "still.hidden" to Finding.DIRECTORY_MISSING).mapValues { Observation(it.value) }
        val recovered = Observation(Finding.VALID, 1_700_000_000_000L)
        val result = checkTargets(apps) { batch, global ->
            if (global) {
                assertEquals(listOf("hidden", "still.hidden"), batch.map { it.pkg })
                ProbeResult(mapOf("hidden" to recovered), "partial", completed = false)
            } else ProbeResult(first, "ready")
        }
        assertEquals(first + ("hidden" to recovered), result.observations)
    }

    @Test fun unavailableGlobalViewPreservesUnreadable() {
        val observations = mapOf("hidden" to Observation(Finding.DIRECTORY_MISSING))
        val result = checkTargets(targets("hidden")) { _, global ->
            ProbeResult(if (global) emptyMap() else observations, "")
        }
        assertEquals(observations, result.observations)
        assertEquals(Registration.UNREADABLE, result.observations.getValue("hidden").finding.registration)
    }

    @Test fun noRepeatAfterDenialOrAccessibleDirectoryWithNoFile() {
        for (finding in listOf(null, Finding.MISSING, Finding.DENIED, Finding.ACCESS)) {
            val results = if (finding == null) emptyMap() else mapOf("app" to Observation(finding))
            val result = checkTargets(targets("app")) { _, global ->
                check(!global)
                ProbeResult(results, "")
            }
            assertEquals(results, result.observations)
        }
    }

    @Test fun clearRetriesOnlyOnDirectoryMissingAndSkipsRetryIfCancelled() = runBlocking {
        for (status in listOf(ClearStatus.PARTIAL, ClearStatus.UNKNOWN, ClearStatus.DENIED, ClearStatus.UNSAFE_TYPE)) {
            val calls = mutableListOf<Boolean>()
            val outcome = runClearPipeline(
                forceStop = false,
                stop = { error("Unexpected force-stop") },
                clear = { global ->
                    calls.add(global)
                    ClearResponse("app", status, if (status == ClearStatus.PARTIAL) 1 else 0)
                },
                reprobe = { Observation(Finding.MISSING) }
            )
            assertEquals(listOf(false), calls)
            assertEquals(status, outcome.response.status)
        }

        val retryCalls = mutableListOf<Boolean>()
        val retried = runClearPipeline(
            forceStop = false,
            stop = { true },
            clear = { global ->
                retryCalls.add(global)
                if (global) ClearResponse("app", ClearStatus.CLEARED, 1)
                else ClearResponse("app", ClearStatus.DIRECTORY_MISSING, 0)
            },
            reprobe = { Observation(Finding.MISSING) }
        )
        assertEquals(listOf(false, true), retryCalls)
        assertEquals(ClearStatus.CLEARED, retried.response.status)
    }

    @Test fun clearCompletesReprobeEvenIfCancelledDuringDeletion() = runBlocking {
        var reprobed = false
        var retried = false
        val job = Job()
        val runner = launch(job) {
            runClearPipeline(
                forceStop = false,
                stop = { true },
                clear = { global ->
                    if (global) retried = true
                    job.cancel()
                    ClearResponse("app", ClearStatus.CLEARED, 1)
                },
                reprobe = {
                    reprobed = true
                    Observation(Finding.MISSING)
                }
            )
        }
        runner.join()
        assertTrue(reprobed)
        assertFalse(retried)
    }

    @Test fun clearSkipsRetryAndStillReprobesWhenCancelledOnDirectoryMissing() = runBlocking {
        var clearCalls = 0
        var retryCalls = 0
        var reprobeCalls = 0
        val job = Job()
        val runner = launch(job) {
            runClearPipeline(
                forceStop = false,
                stop = { true },
                clear = { global ->
                    if (global) {
                        retryCalls++
                        ClearResponse("app", ClearStatus.CLEARED, 1)
                    } else {
                        clearCalls++
                        job.cancel()
                        ClearResponse("app", ClearStatus.DIRECTORY_MISSING, 0)
                    }
                },
                reprobe = {
                    reprobeCalls++
                    Observation(Finding.DIRECTORY_MISSING)
                }
            )
        }
        runner.join()
        assertEquals(1, clearCalls)
        assertEquals(0, retryCalls)
        assertEquals(1, reprobeCalls)
    }

    @Test fun clearAbortsBeforeDispatchWhenAlreadyCancelled() = runBlocking {
        var cleared = false
        var reprobed = false
        val job = Job()
        job.cancel()
        val caught = try {
            runBlocking(job) {
                runClearPipeline(
                    forceStop = false,
                    stop = { true },
                    clear = {
                        cleared = true
                        ClearResponse("app", ClearStatus.CLEARED, 1)
                    },
                    reprobe = {
                        reprobed = true
                        Observation(Finding.MISSING)
                    }
                )
            }
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(caught)
        assertFalse(cleared)
        assertFalse(reprobed)
    }
}
