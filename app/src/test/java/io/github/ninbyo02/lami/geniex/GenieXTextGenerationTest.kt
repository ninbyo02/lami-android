package io.github.ninbyo02.lami.geniex

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenieXTextGenerationTest {
    private val prompt = "Make a breakout game.\nAssistant: "
    private val limit = GENIEX_CHAT_MAX_OUTPUT_TOKENS
    private val first = GenieXCompletion("length", 90L, limit.toLong(), 300L)

    @Test fun continuesFromTheExactAssistantPrefixAndCombinesMetrics() = runBlocking {
        val prefix = "```html\n<script>const speed = "
        val suffix = "5;\n</script>\n</html>\n```"
        val output = StringBuilder()
        var continuations = 0

        val result = generateGenieXText(
            prompt, limit, output,
            generate = { input, maxTokens ->
                assertEquals(prompt, input)
                assertEquals(3072, maxTokens)
                output.append(prefix)
                first
            },
            continueGeneration = { input, maxTokens ->
                continuations += 1
                assertEquals(prompt + prefix, input)
                assertEquals(902, maxTokens)
                output.append(suffix)
                GenieXCompletion("stop", 3162L, 37L, 100L)
            },
        )

        assertEquals(1, continuations)
        assertEquals(prefix + suffix, output.toString())
        assertEquals(GenieXCompletion("stop", 90L, 3109L, 400L), result)
    }

    @Test fun skipsContinuationWhenTheFirstRunCannotSafelyContinue() = runBlocking {
        val cases = listOf(
            first.copy(finishReason = "stop"),
            first.copy(finishReason = "context_length"),
            first.copy(inputTokens = 992L),
            first.copy(inputTokens = null),
            first.copy(outputTokens = null),
            first.copy(outputTokens = 3069L),
        )
        for (completion in cases) {
            val result = generateGenieXText(
                prompt, limit, StringBuilder("partial"),
                generate = { _, _ -> completion },
                continueGeneration = { _, _ -> error("Unexpected continuation for $completion") },
            )
            assertEquals(completion, result)
        }
    }

    @Test fun ordinaryGenerationKeepsItsSinglePass() = runBlocking {
        val truncated = first.copy(outputTokens = GENIEX_DEFAULT_MAX_OUTPUT_TOKENS.toLong())
        val result = generateGenieXText(
            prompt, GENIEX_DEFAULT_MAX_OUTPUT_TOKENS, StringBuilder("partial"),
            generate = { _, _ -> truncated },
            continueGeneration = { _, _ -> error("Ordinary generation must finish in one pass") },
        )
        assertEquals(truncated, result)
    }

    @Test fun reportsContextExhaustionWhenTheOneContinuationUsesItsBudget() = runBlocking {
        var continuations = 0
        val result = generateGenieXText(
            prompt, limit, StringBuilder("partial"),
            generate = { _, _ -> first },
            continueGeneration = { _, maxTokens ->
                continuations += 1
                GenieXCompletion("length", 3162L, maxTokens.toLong(), 100L)
            },
        )
        assertEquals(1, continuations)
        assertEquals(GenieXCompletion("context_length", 90L, 3974L, 400L), result)
    }

    @Test fun preservesThePartialReplyWhenContinuationFails() = runBlocking {
        val output = StringBuilder("partial")
        val result = generateGenieXText(
            prompt, limit, output,
            generate = { _, _ -> first },
            continueGeneration = { _, _ ->
                output.append(" extension")
                null
            },
        )
        assertEquals("partial extension", output.toString())
        assertEquals("length", result.finishReason)
        assertNull(result.outputTokens)
        assertNull(result.decodeDurationNs)
    }

    @Test fun cancellationAfterTheFirstPassPreventsContinuation() = runBlocking {
        val job = launch {
            generateGenieXText(
                prompt, limit, StringBuilder("partial"),
                generate = { _, _ ->
                    currentCoroutineContext().cancel()
                    first
                },
                continueGeneration = { _, _ -> error("Cancelled generation attempted to continue") },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
    }
}
