package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CodeModeSandboxTest {
    private val status = TaskCapability.RUNTIME_STATUS.id
    private val demo = TaskCapability.CONFIRMED_NOOP.id

    @Test
    fun boundedComputationAndMixedPlan() {
        val tokens = mutableListOf("N:3", "N:1", "SUB", "EMIT_STATUS", "N:1", "EMIT_NOOP")
        val program = CodeModeProgram.verified(tokens)
        tokens.clear()
        assertEquals(listOf(status, status, demo), program.evaluate())
    }

    @Test
    fun rejectsUnknownMalformedAndOverBudgetInstructions() {
        for (tokens in listOf(
            emptyList(), listOf("N:1", "FILE_READ"), listOf("N:1", "EMIT_CALENDAR"),
            listOf("ADD"), listOf("N:1"), listOf("N:1", "N:1", "EMIT_STATUS"),
            listOf("N:01", "EMIT_STATUS"), listOf("N:1025", "EMIT_STATUS"),
            List(97) { "N:1" },
            List(17) { "N:1" } + List(16) { "ADD" } + "EMIT_STATUS",
            List(4) { listOf("N:1", "EMIT_STATUS") }.flatten(),
        )) {
            rejected { CodeModeProgram.verified(tokens) }
        }
        for (tokens in listOf(
            listOf("N:4", "EMIT_STATUS"),
            listOf("N:0", "EMIT_STATUS"),
            listOf("N:3", "EMIT_STATUS", "N:1", "EMIT_NOOP"),
            listOf("N:0", "N:1", "SUB", "EMIT_STATUS"),
            listOf("N:1024", "N:1024", "MUL", "EMIT_STATUS"),
        )) {
            rejected { CodeModeProgram.verified(tokens).evaluate() }
        }
    }

    @Test
    fun proposalIsTextOnlyAndGuardRejectsForgedSandboxOutput() = runBlocking {
        if (!BuildConfig.DEBUG) {
            try {
                CodeModeCoordinator.propose("承認デモ", CodeModeTemplateGenerator)
                fail("Release must not propose Code Mode")
            } catch (_: IllegalStateException) {}
            return@runBlocking
        }
        val raw = CodeModeCoordinator.propose("承認デモ", CodeModeTemplateGenerator)
        assertTrue(raw.contains("confirmedNoop"))
        var reachedSandbox = false
        try {
            CodeModeCoordinator.review(raw, { listOf("N:1", "FILE_READ") }) {
                reachedSandbox = true
                listOf(status)
            }
            fail("Unknown instructions must be rejected")
        } catch (_: IllegalArgumentException) {}
        assertFalse(reachedSandbox)
        try {
            CodeModeCoordinator.review(raw, { listOf("N:1", "EMIT_STATUS") }) { listOf(demo) }
            fail("Forged output must be rejected")
        } catch (_: IllegalArgumentException) {}
        try {
            CodeModeCoordinator.review(raw, { listOf("N:1", "EMIT_STATUS") }) {
                throw CancellationException("cancelled")
            }
            fail("Cancellation must not create a review")
        } catch (_: CancellationException) {}
    }

    @Test
    fun guardedPlanRetainsApprovalAndBindsSourceDigest() = runBlocking {
        if (!BuildConfig.DEBUG) {
            try {
                CodeModeCoordinator.review("export default plan([lami.runtimeStatus()]);", { error("must not compile") }) {
                    error("must not execute")
                }
                fail("Release must not review Code Mode")
            } catch (_: IllegalStateException) {}
            return@runBlocking
        }
        val source = "export default plan([lami.confirmedNoop()]);"
        val compile: suspend (String) -> List<String> = { listOf("N:1", "EMIT_NOOP") }
        val review = CodeModeCoordinator.review(source, compile) { it.evaluate() }
        val changed = CodeModeCoordinator.review("$source ", compile) { it.evaluate() }
        val policy = TaskPolicy()
        val descriptors = review.plan.descriptors(policy)
        assertEquals(demo, descriptors.single().capabilityId)
        assertTrue(descriptors.single().requiresApproval)
        assertEquals(EffectKind.WRITE, descriptors.single().effect)
        assertNotEquals(review.sourceDigest, changed.sourceDigest)
        assertNotEquals(
            review.plan.fingerprint(null, policy, descriptors),
            changed.plan.fingerprint(null, policy, changed.plan.descriptors(policy)),
        )
    }

    private fun rejected(block: () -> Any?) {
        try {
            block()
            fail("Expected rejection")
        } catch (_: IllegalArgumentException) {}
    }
}
