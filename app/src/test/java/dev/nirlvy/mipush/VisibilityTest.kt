package dev.nirlvy.mipush

import org.junit.Assert.assertEquals
import org.junit.Test

class VisibilityTest {
    private fun targets(vararg names: String) = names.mapIndexed { index, pkg -> Target(pkg, 10010 + index, "CE") }

    @Test fun retryOnlyInvisibleDirectoriesAndKeepTheFirstPass() {
        val apps = targets("visible", "hidden", "denied", "still.hidden")
        val first = mapOf("visible" to Finding.INVALID, "hidden" to Finding.DIRECTORY_MISSING,
            "denied" to Finding.DENIED, "still.hidden" to Finding.DIRECTORY_MISSING)
        val result = checkTargets(apps) { batch, global ->
            if (global) {
                assertEquals(listOf("hidden", "still.hidden"), batch.map { it.pkg })
                ProbeResult(mapOf("hidden" to Finding.VALID), "partial")
            } else ProbeResult(first, "ready")
        }
        assertEquals(first + ("hidden" to Finding.VALID), result.observations)
    }

    @Test fun unavailableGlobalViewPreservesUnreadable() {
        val observations = mapOf("hidden" to Finding.DIRECTORY_MISSING)
        val result = checkTargets(targets("hidden")) { _, global ->
            ProbeResult(if (global) emptyMap() else observations, "")
        }
        assertEquals(observations, result.observations)
        assertEquals(Registration.UNREADABLE, result.observations.getValue("hidden").registration)
    }

    @Test fun noRepeatAfterDenialOrAccessibleDirectoryWithNoFile() {
        for (results in listOf(emptyMap(), mapOf("app" to Finding.MISSING), mapOf("app" to Finding.DENIED))) {
            val result = checkTargets(targets("app")) { _, global ->
                check(!global)
                ProbeResult(results, "")
            }
            assertEquals(results, result.observations)
        }
    }
}
