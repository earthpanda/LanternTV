package com.dongpiandi.douyintv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class SourceFallbackTest {
    @Test fun successfulPrimaryNeverCallsBackup() = runTest {
        var backupCalled = false
        val result = firstUsableSource(listOf<suspend () -> List<Int>>(
            { listOf(1) },
            { backupCalled = true; listOf(2) },
        )) { it.isNotEmpty() }
        assertEquals(listOf(1), result)
        assertEquals(false, backupCalled)
    }

    @Test fun prefersFirstUsableAndSkipsEmptyResponses() = runTest {
        val calls = mutableListOf<Int>()
        val result = firstUsableSource(listOf(
            { calls += 1; emptyList<Int>() },
            { calls += 2; listOf(2) },
            { calls += 3; listOf(3) },
        )) { it.isNotEmpty() }
        assertEquals(listOf(2), result)
        assertEquals(listOf(1, 2), calls)
    }

    @Test fun preservesTheFirstFailureAndDoesNotSwallowCancellation() = runTest {
        val error = IllegalStateException("first")
        try {
            firstUsableSource(listOf<suspend () -> List<Int>>({ throw error }, { emptyList() })) { it.isNotEmpty() }
            fail("expected first failure")
        } catch (actual: IllegalStateException) { assertSame(error, actual) }
        var nextCalled = false
        try {
            firstUsableSource(listOf<suspend () -> List<Int>>(
                { throw CancellationException("cancelled") },
                { nextCalled = true; listOf(1) },
            )) { it.isNotEmpty() }
            fail("expected cancellation")
        } catch (_: CancellationException) { assertEquals(false, nextCalled) }
    }
}
