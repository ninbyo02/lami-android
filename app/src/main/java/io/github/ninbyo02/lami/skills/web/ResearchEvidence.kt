package io.github.ninbyo02.lami.skills.web

internal data class ResearchExcerpt(
    val document: ResearchDocument,
    val lines: List<Pair<Int, String>>,
    val developerQuote: ResearchQuote? = null,
)

internal fun researchExcerpts(issue: ResearchIssue, documents: List<ResearchDocument>): List<ResearchExcerpt> {
    val words = researchTerms("${issue.question} ${issue.webQuery} ${issue.paperQuery}").take(32)
    val identifier = researchTerms(issue.question).filter(String::isModelIdentifier).singleOrNull()
        ?: researchTerms(issue.webQuery).filter(String::isModelIdentifier).singleOrNull()
    val tableAlias = identifier?.takeIf { it.substringAfterLast('.', "") in modelFileExtensions }
        ?.substringBeforeLast('.')?.substringAfterLast('-')?.substringAfterLast('_')
        ?.takeIf { it in words }

    fun score(text: String): Int = words.sumOf { if (text.contains(it, ignoreCase = true)) it.length else 0 }

    return documents.map { document ->
        val source = document.original.lines
        val scopedIdentifier = identifier?.takeIf {
            document.developerScope != null && issue.developerScope?.containsSource(document.original.url) == true
        }
        val matched = scopedIdentifier?.let { findModelLine(source, it, tableAlias) }
        val family = scopedIdentifier?.takeWhile(Char::isLetterOrDigit)
        val ranked = source.indices.filterNot { index ->
            if (family == null) false else {
                val rowId = source[index].modelCell()
                rowId != scopedIdentifier && rowId.takeWhile(Char::isLetterOrDigit) == family && rowId.isModelIdentifier()
            }
        }.map { it to score(source[it]) }.sortedByDescending { it.second }
        val selected = (listOfNotNull(matched?.row, matched?.header) + ranked.map { it.first })
            .distinct().take(3).sorted()
        val excerpt = ResearchExcerpt(
            document,
            selected.map { it + 1 to cleanWebSearchText(source[it], 220) },
            matched?.let { ResearchQuote(document.id, it.row + 1, source[it.row], ResearchSourceRole.DEVELOPER, fromModelRow = true) },
        )
        excerpt to (score(document.title) * 2 + ranked.take(3).sumOf { it.second })
    }.sortedWith(compareByDescending<Pair<ResearchExcerpt, Int>> { it.first.developerQuote != null }
        .thenByDescending { it.second }).take(5).map { it.first }
}

private val researchWords = Regex("[A-Za-z0-9][A-Za-z0-9._-]+|[一-龯々]{2,}|[ァ-ヺー]{2,}")
private val modelId = Regex("[a-z][a-z0-9]*(?:[-_][a-z0-9]+)+(?:\\.[a-z0-9]+)*")
private val modelFileExtensions = setOf("bin", "gguf", "onnx", "pt", "safetensors", "tflite")
private val sizeAtStart = Regex("(?i)^\\d+(?:\\.\\d+)?\\s*(?:[kmgt]i?b|[kmgt])(?:\\s|$)")
private val sizeTableHeader = Regex("(?i)(?:model|モデル)(?:\\s+(?:name|id|file))?\\s+(?:disk|size|容量|サイズ)(?:\\s.*)?")

private fun researchTerms(text: String): List<String> = researchWords.findAll(text)
    .map { it.value.lowercase().trimEnd('.', '-', '_') }.distinct().toList()

private fun String.isModelIdentifier(): Boolean =
    modelId.matches(this) && (any(Char::isDigit) || substringAfterLast('.', "") in modelFileExtensions)

private fun String.modelCell(): String = substringBefore(' ').trim('`', '"').lowercase()

private data class ModelLine(val row: Int, val header: Int? = null)

private fun findModelLine(lines: List<String>, identifier: String, tableAlias: String?): ModelLine? {
    val exact = lines.indexOfFirst { line ->
        line.length in 12..180 && line.modelCell() == identifier && line.substringAfter(' ', "").any(Char::isLetterOrDigit)
    }
    if (exact >= 0) return ModelLine(exact)
    if (tableAlias == null) return null

    // A model file can be listed under a short name in a size table.
    // Require a matching first column and the size header to exclude sibling models.
    for ((row, line) in lines.withIndex()) {
        if (line.length !in 12..180 || line.modelCell() != tableAlias ||
            !sizeAtStart.containsMatchIn(line.substringAfter(' ', ""))
        ) continue
        val header = (row - 1 downTo 0).firstOrNull { !sizeAtStart.containsMatchIn(lines[it].substringAfter(' ', "")) }
        if (header != null && sizeTableHeader.matches(lines[header])) return ModelLine(row, header)
    }
    return null
}
