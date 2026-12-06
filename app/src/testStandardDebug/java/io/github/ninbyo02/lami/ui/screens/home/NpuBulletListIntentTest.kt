package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class NpuBulletListIntentTest {
    private val prompt = "休日に公園へ散歩に行く人へ、準備と楽しみ方を日本語で案内してください。前置きや箇条書きを使わず、三文、八十字から百二十字程度の自然な本文だけを返してください。"
    private val response = "休日の公園散歩は、リフレッシュに最適です。歩きやすい靴と飲み物を用意し、自然の音や緑を心ゆくまで楽しんでください。美味しいお菓子を少し持参すれば、さらに充実したひとときになりますよ。"

    private fun evaluate(text: String, input: String = prompt) = evaluateNpuStandardRouteQualityCandidate(
        rawOutput = text, sanitizedOutput = text, inputPrompt = input, conversationApiUsed = true,
    )

    @Test fun observedProsePromptAcceptsPartialSentencesAsWellAsTheFinalText() {
        for (partial in listOf("休日の公園散歩は、", "休日の公園散歩は、リフレッシュに最適です。", response)) {
            val candidate = evaluate(partial)
            assertEquals(candidate.reason, NPU_S1_OUTPUT_QUALITY_CANDIDATE_PASS, candidate.status)
            assertEquals(partial, candidate.preparedOutput)
        }
    }

    @Test fun validatedProsePartialsReachSpeechOwnerBeforeTheWholeResponseCompletes() {
        val id = NpuRealtimeSpeechIdentity(1, 2, 3)
        val owner = NpuRealtimeSpeechOwner(id)
        var firstQueuedAt: Int? = null
        val spoken = mutableListOf<String>()
        for (end in 1..response.length) {
            val candidate = evaluate(response.substring(0, end))
            if (candidate.status == NPU_S1_OUTPUT_QUALITY_CANDIDATE_PASS) {
                val emitted = owner.append(candidate.preparedOutput, id).chunks
                if (emitted.isNotEmpty() && firstQueuedAt == null) firstQueuedAt = end
                spoken += emitted
            }
        }
        spoken += owner.finish(evaluate(response).preparedOutput, id, true).chunks
        assertNotNull(firstQueuedAt)
        assertTrue(requireNotNull(firstQueuedAt) < response.length)
        assertEquals(response, spoken.joinToString(""))
    }

    @Test fun affirmativeBulletRequestStillRejectsPlainProseAndAcceptsAList() {
        val input = "公園での準備を箇条書きで説明してください。"
        val rejected = evaluate(response, input)
        assertEquals(NPU_S1_OUTPUT_QUALITY_CANDIDATE_FAIL, rejected.status)
        assertTrue(rejected.reason.contains("bullet_list_requirement_not_met"))
        assertEquals(NPU_S1_OUTPUT_QUALITY_CANDIDATE_PASS,
            evaluate("- 歩きやすい靴を用意する\n- 飲み物を持参する", input).status)
    }

    @Test fun explicitPositiveBulletCountRemainsEnforced() {
        val candidate = evaluate("- 歩きやすい靴を用意する\n- 飲み物を持参する", "準備を3つの箇条書きで説明してください。")
        assertEquals(NPU_S1_OUTPUT_QUALITY_CANDIDATE_FAIL, candidate.status)
        assertTrue(candidate.reason.contains("bullet_list_requirement_not_met"))
    }

    @Test fun explicitNegationFormsDoNotCreateAnAffirmativeRequirement() {
        for (input in listOf(
            "箇条書きを使わず本文で", "箇条書きは使わないでください", "箇条書きを使用しないで", 
            "箇条書きを使用せず", "箇条書きを用いず", "箇条書きにしないで", "箇条書きではなく本文で", 
            "箇条書きでなく本文で", "箇条書きなしで", "箇条書きは不要", "箇条書きを避けて", "箇条書きの形式を使わず", 
        )) assertFalse(input, npuPromptRequiresBulletList(input))
    }

    @Test fun unrecognizedOrSeparatePositiveMentionsKeepTheRequirement() {
        for (input in listOf("箇条書きで", "箇条書きを使って", "箇条書きについて", "箇条書きは不要ですが、最後に箇条書きでまとめて")) {
            assertTrue(input, npuPromptRequiresBulletList(input))
        }
        assertFalse(npuPromptRequiresBulletList("自然な文章で説明してください。"))
    }

    @Test fun negatedFormattingRequestDoesNotBypassContaminationAndPlaceholderChecks() {
        for (output in listOf(
            "<start_of_turn>user\n休日の公園散歩です。", "<start_of_turn", "Assistant: Assistant: 休日の公園散歩です。",
            "[名前]さん、公園を楽しみましょう。", "Q: 公園へ行きますか A: はい。",
        )) assertEquals(output, NPU_S1_OUTPUT_QUALITY_CANDIDATE_FAIL, evaluate(output).status)
    }
}
