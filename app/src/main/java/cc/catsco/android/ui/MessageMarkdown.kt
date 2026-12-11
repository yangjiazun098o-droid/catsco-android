package cc.catsco.android.ui

import org.commonmark.node.Heading
import org.commonmark.node.Node
import org.commonmark.node.Paragraph

internal class StreamingMarkdownDocument private constructor(
    val text: String,
    val blocks: List<Node>,
    private val stableEnd: Int,
    private val stableBlocks: Int,
) {
    companion object {
        fun parse(
            text: String,
            prior: StreamingMarkdownDocument?,
            parseBlocks: (String) -> List<Node>,
            reuseBlock: (Node, Node) -> Boolean,
        ): StreamingMarkdownDocument {
            if (prior?.text == text) return prior
            val append = prior?.takeIf { text.startsWith(it.text) }
            val offset = append?.stableEnd ?: 0
            val prefixCount = append?.stableBlocks ?: 0
            val suffix = parseBlocks(text.substring(offset))
            val blocks = buildList(prefixCount + suffix.size) {
                if (append != null) addAll(append.blocks.subList(0, prefixCount))
                suffix.forEachIndexed { index, block ->
                    block.unlink()
                    val old = prior?.blocks?.getOrNull(prefixCount + index)
                    add(if (old != null && reuseBlock(block, old)) old else block)
                }
            }

            // The next fragment can still change the last block, or define a link used
            // earlier. Only freeze closed, single-line headings or paragraphs without
            // reference, HTML, table or code delimiters. Parse complex blocks together.
            var stableEnd = offset
            var stableBlocks = prefixCount
            for (block in suffix) {
                if (block !is Paragraph && block !is Heading) break
                val end = text.indexOf('\n', stableEnd)
                if (end <= stableEnd || text.getOrNull(end + 1) != '\n') break
                if ((stableEnd until end).any { text[it] in "[`~<|\r" }) break
                stableEnd = end + 2
                while (text.getOrNull(stableEnd) == '\n') stableEnd++
                stableBlocks++
            }
            return StreamingMarkdownDocument(text, blocks, stableEnd, stableBlocks)
        }
    }
}

private val code = Regex("(`{3,}|~{3,})[\\s\\S]*?(?:\\1|\\z)|(`+)[\\s\\S]*?\\2")
private val spacedBold = Regex("(?<!\\\\)\\*\\*[\\p{Z}\\t]*((?:(?!\\r?\\n[\\p{Z}\\t]*\\r?\\n)[^*])+?)\\*\\*")

/** Compatibility for Chinese bold punctuation that violates CommonMark delimiter rules. */
internal fun normalizeMessageMarkdown(text: String): String {
    if ("**" !in text) return text
    fun normalizePlain(value: String) = spacedBold.replace(value) { match ->
        val content = match.groupValues[1]
        if (content.any { it in '\u3400'..'\u9fff' && it.isLetter() }) {
            val trimmed = content.trim()
            val first = trimmed.indexOfFirst(Char::isLetterOrDigit)
            val last = trimmed.indexOfLast(Char::isLetterOrDigit)
            trimmed.take(first) + "**" + trimmed.substring(first, last + 1) + "**" + trimmed.substring(last + 1)
        } else match.value
    }
    return buildString {
        var start = 0
        code.findAll(text).forEach { match ->
            append(normalizePlain(text.substring(start, match.range.first)))
            append(match.value)
            start = match.range.last + 1
        }
        append(normalizePlain(text.substring(start)))
    }
}
