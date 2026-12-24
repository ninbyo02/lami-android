package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.BuildConfig
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** CM-03 integration boundary: a generator can propose source, never a TaskPlan or authority. */
internal fun interface CodeModeSourceGenerator {
    suspend fun propose(request: String): String
}

internal data class CodeModeReview(val plan: TaskPlan, val sourceDigest: String)

internal object CodeModeCoordinator {
    const val SANDBOX_SAMPLE = "const count: number = 1 + 1;\nexport default plan([...repeat(count, lami.runtimeStatus())]);"

    // A future Master Coder adapter implements CodeModeSourceGenerator. No model/tool
    // execution is implied by accepting its text; review must still run separately.
    suspend fun propose(request: String, generator: CodeModeSourceGenerator): String {
        check(BuildConfig.DEBUG)
        require(request.length in 1..120)
        val source = generator.propose(request.trim())
        currentCoroutineContext().ensureActive()
        require(source.length in 1..CodeModePlan.MAX_SOURCE_LENGTH)
        return source
    }

    suspend fun review(
        source: String,
        compile: suspend (String) -> List<String>,
        executeIsolated: suspend (CodeModeProgram) -> List<String>,
    ): CodeModeReview {
        check(BuildConfig.DEBUG)
        require(source.length in 1..CodeModePlan.MAX_SOURCE_LENGTH)
        // Independent host-side guard of compiler output, before the IPC boundary.
        val program = CodeModeProgram.verified(compile(source))
        // The guard calculates the expected finite, pure result independently of
        // the sandbox response. This never dispatches a Task or accesses app data.
        val expected = program.evaluate()
        val ids = executeIsolated(program)
        currentCoroutineContext().ensureActive()
        require(ids == expected) { "Code Mode隔離結果が検証結果と一致しません。" }
        val digest = hashFields("code-mode-source-v1", source)
        return CodeModeReview(CodeModePlan.fromSandboxOutput(ids, digest), digest)
    }
}

/** Explicit local, deterministic proposal provider. Not an LLM or Master Coder implementation. */
internal object CodeModeTemplateGenerator : CodeModeSourceGenerator {
    override suspend fun propose(request: String): String = when (request.trim().removeSuffix("。")) {
        "端末の状態を確認", "端末診断", "診断" ->
            CodeModePlan.SAMPLE_SOURCE
        "端末の状態を2回確認", "端末診断を2回" ->
            CodeModeCoordinator.SANDBOX_SAMPLE
        "承認デモ", "承認デモを実行" ->
            "export default plan([lami.runtimeStatus(), lami.confirmedNoop()]);"
        else -> error("定型提案に対応していません。端末診断・端末診断を2回・承認デモから選んでください。")
    }
}
