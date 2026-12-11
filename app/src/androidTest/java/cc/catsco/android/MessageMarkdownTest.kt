package cc.catsco.android

import cc.catsco.android.ui.normalizeMessageMarkdown
import cc.catsco.android.ui.StreamingMarkdownDocument
import cc.catsco.android.ui.tableColumnWidths
import cc.catsco.android.ui.readableMessageSpans
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.commonmark.parser.Parser
import org.commonmark.node.StrongEmphasis
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.renderer.html.HtmlRenderer

class MessageMarkdownTest {
    @Test fun streamingMarkdownReusesClosedParagraphsAndKeepsComplexMarkdownEquivalent() {
        val extensions = listOf(TablesExtension.create())
        val parser = Parser.builder().extensions(extensions).build()
        val renderer = HtmlRenderer.builder().extensions(extensions).build()
        lateinit var parsedSource: String
        fun parse(text: String, previous: StreamingMarkdownDocument? = null) = StreamingMarkdownDocument.parse(
            text, previous,
            parseBlocks = { source ->
                parsedSource = source
                generateSequence(parser.parse(normalizeMessageMarkdown(source)).firstChild) { it.next }.toList()
            },
            reuseBlock = { _, _ -> false },
        ).also { document ->
            assertEquals(renderer.render(parser.parse(normalizeMessageMarkdown(text))),
                document.blocks.joinToString("") { renderer.render(it) })
        }

        val prefix = "# 摘要\n\n" + (1..40).joinToString("") { "第 $it 段 ** 「重点」。**\n\n" }
        val first = parse(prefix + "继续")
        val complex = "继续阅读 [链接][ref]。\n\n| A | B |\n|---|---|\n|甲|乙|\n\n- 清单一\n- 清单二\n\n```text\n** 中文 **\n```"
        val next = parse(prefix + complex, first)
        assertEquals(complex, parsedSource)
        assertSame(first.blocks.first(), next.blocks.first())
        assertSame(first.blocks[40], next.blocks[40])

        val resolved = complex + "\n\n[ref]: https://example.com"
        parse(prefix + resolved, next)
        assertEquals(resolved, parsedSource)
        val corrected = "# 修正标题\n\n" + resolved
        parse(corrected, next)
        assertEquals(corrected, parsedSource)
    }

    @Test fun realMarkwonEmphasisUsesTheSameReadingWeightRule() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val renderer = io.noties.markwon.Markwon.create(context)
        val source = renderer.toMarkdown("**短重点**，**${"较长的一段文字".repeat(20)}**")
        val result = readableMessageSpans(source, androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) as android.text.Spanned
        assertEquals(source.toString(), result.toString())
        assertEquals(1, result.getSpans(0, result.length, io.noties.markwon.core.spans.StrongEmphasisSpan::class.java).size)
        assertEquals(2, result.getSpans(0, result.length, android.text.style.TypefaceSpan::class.java).size)
    }
    @Test fun compactTableKeepsDatesReadableAndLongNamesWithinViewport() {
        val widths = tableColumnWidths(listOf(280f, 110f), 300f)
        assertEquals(110f, widths[1], .1f)
        assertEquals(300f, widths.sum(), .1f)
        assertTrue(widths[0] >= 128f)
        assertEquals(listOf(240f, 240f, 240f), tableColumnWidths(listOf(240f, 240f, 240f), 300f))
    }

    @Test fun longEmphasisUsesMediumWeightWithoutLosingTextOrShortHighlights() {
        val source = android.text.SpannableStringBuilder("重点 " + "较长的一段文字".repeat(20))
        source.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, 2, 33)
        source.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 3, source.length, 33)
        val result = readableMessageSpans(source, androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) as android.text.Spanned
        assertEquals(source.toString(), result.toString())
        assertEquals(1, result.getSpans(0, result.length, android.text.style.StyleSpan::class.java).size)
        assertEquals(2, result.getSpans(0, result.length, android.text.style.TypefaceSpan::class.java).size)
        assertEquals(2, source.getSpans(0, source.length, android.text.style.StyleSpan::class.java).size)
    }
    @Test fun formatsLegacyChineseBoldWithoutChangingStoredText() {
        val raw = "先说结论：** 「示例公司」属于关联主体。**后续内容。"
        val normalized = normalizeMessageMarkdown(raw)
        assertEquals("先说结论：「**示例公司」属于关联主体**。后续内容。", normalized)
        val paragraph = Parser.builder().build().parse(normalized).firstChild
        assertTrue(paragraph.firstChild.next is StrongEmphasis)
        assertEquals(normalized, normalizeMessageMarkdown(raw.replace("** 「", "**「")))
        assertEquals("**中文\n内容**。", normalizeMessageMarkdown("**\u00a0中文\n内容。**"))
    }

    @Test fun codeEscapesAndMathKeepTheirLiteralCharacters() {
        listOf("`** 中文 **`", "``** 中文 **``", "```text\n** 中文 **\n```", "~~~\n** 中文 **\n~~~", "\\** 中文 **", "2 ** 3 ** 2").forEach { raw ->
            assertEquals(raw, raw, normalizeMessageMarkdown(raw))
        }
    }
}
