package io.github.ninbyo02.lami.task

import java.util.Collections

/**
 * CM-02 bounded instruction language. The compiler is untrusted; this verifier
 * is deliberately separate from TypeScript and accepts no arbitrary JS, paths,
 * URLs, arguments, provider descriptors or native calls.
 */
internal class CodeModeProgram private constructor(val instructions: List<String>) {
    companion object {
        const val MAX_INSTRUCTIONS = 96
        const val MAX_STACK = 16
        const val MAX_NUMBER = 1024
        const val MAX_STEPS = 3
        private val literal = Regex("N:(0|[1-9][0-9]{0,3})")

        fun verified(instructions: List<String>): CodeModeProgram {
            require(instructions.size in 1..MAX_INSTRUCTIONS)
            val copy = instructions.toList()
            var stack = 0
            var emits = 0
            for (opcode in copy) {
                when (opcode) {
                    "ADD", "SUB", "MUL" -> {
                        require(stack >= 2)
                        stack--
                    }
                    "EMIT_STATUS", "EMIT_NOOP" -> {
                        require(stack == 1)
                        stack--
                        require(++emits <= MAX_STEPS)
                    }
                    else -> {
                        require(opcode.length <= 16 && literal.matches(opcode) && opcode.substring(2).toInt() <= MAX_NUMBER)
                        require(++stack <= MAX_STACK)
                    }
                }
            }
            require(stack == 0 && emits in 1..MAX_STEPS)
            return CodeModeProgram(Collections.unmodifiableList(copy))
        }
    }

    /** Pure deterministic executor; all allocations and work are statically bounded. */
    fun evaluate(): List<String> {
        val stack = IntArray(MAX_STACK)
        val result = ArrayList<String>(MAX_STEPS)
        var top = 0
        for (opcode in instructions) {
            when (opcode) {
                "ADD", "SUB", "MUL" -> {
                    val right = stack[--top]
                    val left = stack[--top]
                    val value = when (opcode) {
                        "ADD" -> left + right
                        "SUB" -> left - right
                        else -> left * right
                    }
                    require(value in 0..MAX_NUMBER) { "Code Mode arithmetic out of range." }
                    stack[top++] = value
                }
                "EMIT_STATUS", "EMIT_NOOP" -> {
                    val count = stack[--top]
                    require(count in 0..MAX_STEPS && result.size + count <= MAX_STEPS) {
                        "Code Mode step budget exceeded."
                    }
                    val id = if (opcode == "EMIT_STATUS") TaskCapability.RUNTIME_STATUS.id
                        else TaskCapability.CONFIRMED_NOOP.id
                    repeat(count) { result.add(id) }
                }
                else -> stack[top++] = opcode.substring(2).toInt()
            }
        }
        require(result.isNotEmpty())
        return Collections.unmodifiableList(result)
    }
}
