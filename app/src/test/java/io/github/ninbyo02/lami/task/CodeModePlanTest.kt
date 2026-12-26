package io.github.ninbyo02.lami.task

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CodeModePlanTest {
    @Test
    fun diagnosticPlanUsesExistingPolicy() {
        val id = TaskCapability.RUNTIME_STATUS.id
        val plan = CodeModePlan.diagnosticPlan(listOf(id, id))
        assertEquals(listOf(TaskCapability.RUNTIME_STATUS, TaskCapability.RUNTIME_STATUS), plan.steps)
        val descriptors = plan.descriptors(TaskPolicy(requireStatusApproval = true))
        assertEquals(2, descriptors.size)
        descriptors.forEach {
            assertEquals(EffectKind.READ_ONLY, it.effect)
            assertEquals("{}", it.inputJson)
            assertTrue(it.requiresApproval)
        }
    }

    @Test
    fun compilerCannotExpandAuthority() {
        val id = TaskCapability.RUNTIME_STATUS.id
        for (ids in listOf(
            emptyList(), List(4) { id }, listOf("unknown"),
            listOf(TaskCapability.CONFIRMED_NOOP.id), listOf(TaskCapability.CALENDAR_WEEK.id),
            listOf(id, TaskCapability.CONFIRMED_NOOP.id),
        )) {
            try {
                CodeModePlan.diagnosticPlan(ids)
                fail("Unexpected plan for $ids")
            } catch (_: IllegalArgumentException) {
                // Untrusted compiler output must fail closed.
            }
        }
    }
}
