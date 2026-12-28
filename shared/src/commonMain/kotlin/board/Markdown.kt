package board

/** One piece of a Markdown page. Text keeps its inline marks (bold, code, links) for the UI to draw. */
sealed interface Block {
    data class Heading(val level: Int, val text: String) : Block
    data class Paragraph(val text: String) : Block
    data class Item(val depth: Int, val marker: String, val text: String) : Block
    data class Code(val language: String, val text: String) : Block
    data class Quote(val text: String) : Block
    data class Table(val rows: List<List<String>>) : Block
    data object Rule : Block
}

private val heading = Regex("""^\s{0,3}(#{1,6})\s+(.*?)\s*#*$""")
private val item = Regex("""^(\s*)([-*+]|\d+[.)])\s+(.*)$""")
private val rule = Regex("""^\s{0,3}([-*_])(\s*\1){2,}\s*$""")
private val fence = Regex("""^(\s*)(```+|~~~+)\s*([^\s`]*).*$""")
private val tableLine = Regex("""^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$""")

/** [keepLines] keeps single line breaks, for text people typed rather than wrapped. */
fun parseMarkdown(source: String, keepLines: Boolean = false): List<Block> {
    val join = if (keepLines) "\n" else " "
    val lines = source.replace("\r\n", "\n").split("\n")
    val out = mutableListOf<Block>()
    var i = 0
    fun startsBlock(l: String) = l.isBlank() || heading.matches(l) || item.matches(l) || rule.matches(l) || fence.matches(l) || l.trimStart().startsWith(">")
    fun isTable(at: Int) = at + 1 < lines.size && '|' in lines[at] && '|' in lines[at + 1] && tableLine.matches(lines[at + 1])
    while (i < lines.size) {
        val line = lines[i]
        val f = fence.matchEntire(line)
        val h = heading.matchEntire(line)
        val it = item.matchEntire(line)
        when {
            line.isBlank() -> i++
            f != null -> {
                val indent = f.groupValues[1].length
                val body = mutableListOf<String>()
                i++
                while (i < lines.size && !(lines[i].trim().startsWith(f.groupValues[2]) && lines[i].trim().all { c -> c == f.groupValues[2][0] })) {
                    val l = lines[i++]
                    body += l.drop(minOf(indent, l.length - l.trimStart().length))
                }
                i++
                out += Block.Code(f.groupValues[3], body.joinToString("\n"))
            }
            // Four spaces means code, unless it is a nested list item or carries on from one.
            line.startsWith("    ") && out.lastOrNull() !is Block.Item -> {
                val body = mutableListOf<String>()
                while (i < lines.size && (lines[i].startsWith("    ") || lines[i].isBlank())) body += lines[i++].drop(4)
                out += Block.Code("", body.joinToString("\n").trimEnd())
            }
            h != null -> { out += Block.Heading(h.groupValues[1].length, h.groupValues[2]); i++ }
            rule.matches(line) -> { out += Block.Rule; i++ }
            isTable(i) -> {
                val rows = mutableListOf(cells(line))
                i += 2
                while (i < lines.size && '|' in lines[i] && lines[i].isNotBlank()) rows += cells(lines[i++])
                out += Block.Table(rows.map { r -> List(rows[0].size) { n -> r.getOrElse(n) { "" } } })
            }
            line.trimStart().startsWith(">") -> {
                val body = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) body += lines[i++].trimStart().drop(1).trim()
                out += Block.Quote(body.joinToString("\n"))
            }
            it != null -> {
                var text = it.groupValues[3]
                i++
                while (i < lines.size && lines[i].startsWith(" ") && !startsBlock(lines[i])) text += join + lines[i++].trim()
                val marker = when {
                    text.startsWith("[ ] ") -> "[ ]"
                    text.startsWith("[x] ", ignoreCase = true) -> "[x]"
                    it.groupValues[2][0].isDigit() -> it.groupValues[2]
                    else -> "\u2022"
                }
                if (marker.startsWith("[")) text = text.drop(4)
                out += Block.Item(it.groupValues[1].replace("\t", "    ").length / 2, marker, text)
            }
            else -> {
                var text = line.trim()
                i++
                while (i < lines.size && !startsBlock(lines[i]) && !isTable(i)) text += (if (lines[i - 1].endsWith("  ")) "\n" else join) + lines[i++].trim()
                out += Block.Paragraph(text)
            }
        }
    }
    return out
}

private fun cells(line: String): List<String> {
    val out = mutableListOf(StringBuilder())
    var code = false
    val s = line.trim().removePrefix("|").removeSuffix("|")
    s.forEachIndexed { i, ch ->
        when {
            ch == '`' -> { code = !code; out.last().append(ch) }
            ch == '|' && !code && s.getOrNull(i - 1) != '\\' -> out += StringBuilder()
            ch == '\\' && s.getOrNull(i + 1) == '|' -> {}
            else -> out.last().append(ch)
        }
    }
    return out.map { it.toString().trim() }
}

enum class Ink { Plain, Comment, Text, Number, Keyword, Type, Call, Added, Removed, Place }
data class Mark(val from: Int, val to: Int, val ink: Ink)

private val keywords = ("abstract actual as async await break by case catch class companion const constructor continue data def default defer do elif else enum " +
    "except expect export extends extension false final finally fn for from fun func function get go guard if impl implements import in init inline inout interface internal is " +
    "lambda lateinit let match mut nil None not null object open operator or override package pass private protected protocol pub public raise return sealed self set static " +
    "struct super suspend switch this throw throws trait true True False try type typealias typeof union unowned use val var void weak when where while with yield and").split(" ").toSet()
private val hashComments = setOf("py", "python", "sh", "bash", "zsh", "yml", "yaml", "toml", "rb", "ruby", "conf", "properties", "make", "dockerfile")
private val plainKinds = setOf("txt", "text", "log", "csv", "")

private const val STRING = "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|`[^`\\n]*`"
private const val REST = "|(\\b\\d[\\w.]*)|([A-Za-z_]\\w*)"
private val slashCode = Regex("(//[^\\n]*|/\\*[\\s\\S]*?\\*/|<!--[\\s\\S]*?-->)|($STRING)$REST")
private val hashCode = Regex("(#[^\\n]*)|($STRING)$REST")

/** A light colouring that works for most languages. It is for reading, not a real parser. */
fun highlight(code: String, language: String): List<Mark> {
    val kind = language.lowercase()
    if (kind in plainKinds) return emptyList()
    if (kind == "diff" || kind == "patch") {
        var at = 0
        return code.split("\n").mapNotNull { l ->
            val from = at
            at += l.length + 1
            when {
                l.startsWith("+++") || l.startsWith("---") || l.startsWith("@@") || l.startsWith("diff ") -> Ink.Place
                l.startsWith("+") -> Ink.Added
                l.startsWith("-") -> Ink.Removed
                else -> null
            }?.let { Mark(from, from + l.length, it) }
        }
    }
    return (if (kind in hashComments) hashCode else slashCode).findAll(code).mapNotNull { m ->
        val end = m.range.last + 1
        val ink = when {
            m.groups[1] != null -> Ink.Comment
            m.groups[2] != null -> Ink.Text
            m.groups[3] != null -> Ink.Number
            m.value in keywords -> Ink.Keyword
            m.value[0].isUpperCase() -> Ink.Type
            code.getOrNull(end) == '(' -> Ink.Call
            else -> return@mapNotNull null
        }
        Mark(m.range.first, end, ink)
    }.toList()
}
