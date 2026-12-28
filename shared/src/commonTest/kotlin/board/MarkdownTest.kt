package board

import kotlin.test.*

class MarkdownTest {
    @Test fun readsEachKindOfBlock() {
        val md = "# Title\nsome text\nmore\n\n- one\n  goes on\n  - two\n1. first\n- [x] did it\n\n> quoted\n\n| A | B |\n|---|---|\n| `a|b` | c |\n\n---\n```kotlin\nval x = 1\n\n# not a heading\n```\nend"
        assertEquals(
            listOf(
                Block.Heading(1, "Title"), Block.Paragraph("some text more"), Block.Item(0, "\u2022", "one goes on"), Block.Item(1, "\u2022", "two"),
                Block.Item(0, "1.", "first"), Block.Item(0, "[x]", "did it"), Block.Quote("quoted"),
                Block.Table(listOf(listOf("A", "B"), listOf("`a|b`", "c"))), Block.Rule,
                Block.Code("kotlin", "val x = 1\n\n# not a heading"), Block.Paragraph("end"),
            ), parseMarkdown(md),
        )
    }

    @Test fun unfinishedOrOddInputStillEnds() {
        assertEquals(listOf<Block>(Block.Code("", "a")), parseMarkdown("```\na"))
        listOf("", "|", "a | b", ">", "#", "-", "***", "\t- x\n\t\ty").forEach { parseMarkdown(it) }
    }

    @Test fun indentedCodeAndKeptLines() {
        assertEquals(listOf(Block.Paragraph("run"), Block.Code("", "a\n\n  b"), Block.Paragraph("end")), parseMarkdown("run\n\n    a\n\n      b\n\nend"))
        assertEquals(listOf<Block>(Block.Item(0, "\u2022", "a"), Block.Item(2, "\u2022", "b")), parseMarkdown("- a\n    - b"))
        assertEquals(listOf<Block>(Block.Item(0, "1.", "a\nb")), parseMarkdown("1. a\n   b", keepLines = true))
        assertEquals(listOf<Block>(Block.Paragraph("a\nb")), parseMarkdown("a\nb", keepLines = true))
    }

    @Test fun coloursCode() {
        val code = "val x = \"if\" // if"
        assertEquals(listOf(Ink.Keyword, Ink.Text, Ink.Comment), highlight(code, "kt").map { it.ink })
        assertEquals(listOf(Ink.Place, Ink.Removed, Ink.Added), highlight("@@ 1\n-a\n+b\n c", "diff").map { it.ink })
    }
}
