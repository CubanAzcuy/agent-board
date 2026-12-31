package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.serializer
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import board.res.*
import org.jetbrains.compose.resources.Font

/** Something to read full screen. [diff] is null when there is nothing to compare. */
data class Doc(val title: String, val path: String, val text: String, val language: String, val line: Int? = null, val diff: String? = null, val diffNote: String = "", val more: Boolean = false)

/**
 * Opens a listed file of a task ([kind] "task") or a document of a run ("run"). Text and Markdown are read here;
 * anything a canvas can't draw opens in the board's viewer page, at once, so the browser doesn't take it for a pop-up.
 */
fun openListed(client: BoardClient, scope: CoroutineScope, uri: UriHandler, kind: String, id: String, index: Int, path: String, onRead: (Doc) -> Unit, onProblem: (String) -> Unit) {
    val page = "$boardUrl/view.html?$kind=$id&n=$index"
    if (docKind(path) !in listOf("text", "markdown")) return uri.openUri(page)
    scope.launch {
        client.send(HttpMethod.Get, "/api/view/$kind/$id/$index")?.let {
            val v = boardJson.decodeFromString(serializer<DocView>(), it)
            onProblem(v.problem)
            val line = if (kind == "task") v.line else null
            if (v.problem.isEmpty()) onRead(Doc(v.name, path, v.text, v.name.substringAfterLast('.', ""), line, v.diff, v.diffNote, v.more))
        }
    }
}

/** The documents of the runs shown, above their tasks. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RunDocs(client: BoardClient, runs: List<Run>, modifier: Modifier = Modifier) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var doc by remember { mutableStateOf<Doc?>(null) }
    var problem by remember { mutableStateOf("") }
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        runs.filter { it.docs.isNotEmpty() }.forEach { run ->
            Text("${run.code} documents", color = c.muted, fontSize = 13.sp)
            run.docs.forEachIndexed { i, d ->
                TextButton({ problem = ""; openListed(client, scope, uri, "run", run.id, i, d.path, { doc = it }) { problem = it } }) { Text(d.label.ifBlank { d.path.substringAfterLast('/') }) }
            }
        }
        if (problem.isNotEmpty()) Text(problem, color = c.bad, fontSize = 14.sp)
    }
    doc?.let { Reader(it) { doc = null } }
}

@Composable
private fun mono() = FontFamily(Font(Res.font.mono_regular), Font(Res.font.mono_bold, FontWeight.Bold))

/** Ligatures are off so != and -> show as typed. */
@Composable
private fun codeStyle(font: FontFamily) = LocalTextStyle.current.copy(fontFamily = font, fontSize = 14.sp, lineHeight = 21.sp, letterSpacing = 0.sp, fontFeatureSettings = "liga 0, calt 0")

private enum class Tab(val label: String) { Page("Page"), Code("Code"), Changes("Changes") }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Reader(doc: Doc, onClose: () -> Unit) {
    val c = LocalColors.current
    val markdown = doc.language.lowercase() in listOf("md", "markdown")
    var tab by remember(doc) { mutableStateOf(if (markdown) Tab.Page else Tab.Code) }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().padding(12.dp), shape = RoundedCornerShape(12.dp), color = c.panel, contentColor = c.ink, border = BorderStroke(1.dp, c.line)) {
            Column {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).widthIn(min = 200.dp)) {
                        Text(doc.title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (doc.path.isNotEmpty()) Text(doc.path, color = c.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.StartEllipsis)
                    }
                    val tabs = listOfNotNull(Tab.Page.takeIf { markdown }, Tab.Code, Tab.Changes.takeIf { doc.diff != null || doc.diffNote.isNotEmpty() })
                    if (tabs.size > 1) tabs.forEach { t ->
                        FilterChip(tab == t, { tab = t }, { Text(if (t == Tab.Code && markdown) "Source" else t.label) })
                    }
                    OutlinedButton({ copyText(if (tab == Tab.Changes) doc.diff.orEmpty() else doc.text) }) { Text("Copy") }
                    Button(onClose) { Text("Close") }
                }
                HorizontalDivider(color = c.line)
                when (tab) {
                    Tab.Page -> SelectionContainer {
                        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp), contentAlignment = Alignment.TopCenter) {
                            MarkdownText(doc.text, Modifier.widthIn(max = 820.dp).fillMaxWidth(), keepLines = doc.path.isEmpty())
                        }
                    }
                    Tab.Code -> CodeLines(doc.text, doc.language, doc.line, doc.more)
                    Tab.Changes -> if (doc.diff.isNullOrBlank()) Text(doc.diffNote, Modifier.padding(24.dp), color = c.muted) else CodeLines(doc.diff, "diff", null, false)
                }
            }
        }
    }
}

@Composable
private fun CodeLines(text: String, language: String, line: Int?, more: Boolean) {
    val c = LocalColors.current
    val font = mono()
    val diff = language == "diff"
    val lines = remember(text, language, c) { colored(text, language, c).lines() }
    val list = rememberLazyListState(((line ?: 1) - 4).coerceIn(0, maxOf(0, lines.size - 1)))
    val digits = lines.size.toString().length
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(vertical = 12.dp)) {
            items(lines.size) { i ->
                val back = when {
                    i + 1 == line -> c.warn.copy(alpha = 0.18f)
                    diff && lines[i].startsWith("+") && !lines[i].startsWith("+++") -> c.go.copy(alpha = 0.13f)
                    diff && lines[i].startsWith("-") && !lines[i].startsWith("---") -> c.bad.copy(alpha = 0.13f)
                    else -> Color.Transparent
                }
                Row(Modifier.fillMaxWidth().background(back).padding(horizontal = 20.dp)) {
                    if (!diff) DisableNumbers("${i + 1}".padStart(digits), font)
                    Text(lines[i], Modifier.weight(1f), style = codeStyle(font))
                }
            }
            if (more) item { Text("The file is longer than this. Open it on your Mac to see the rest.", Modifier.padding(20.dp), color = c.muted) }
        }
    }
}

/** Line numbers stay out of what you select and copy. */
@Composable
private fun DisableNumbers(number: String, font: FontFamily) = androidx.compose.foundation.text.selection.DisableSelection {
    Text(number, Modifier.padding(end = 18.dp), color = LocalColors.current.muted.copy(alpha = 0.7f), style = codeStyle(font))
}

private fun AnnotatedString.lines(): List<AnnotatedString> {
    val out = mutableListOf<AnnotatedString>()
    var from = 0
    while (true) {
        val to = text.indexOf('\n', from)
        out += subSequence(from, if (to < 0) length else to)
        if (to < 0) return out
        from = to + 1
    }
}

private fun colored(text: String, language: String, c: Colors) = buildAnnotatedString {
    append(text)
    highlight(text, language).forEach { m ->
        val style = when (m.ink) {
            Ink.Plain -> return@forEach
            Ink.Comment -> SpanStyle(c.muted, fontStyle = FontStyle.Italic)
            Ink.Text, Ink.Added -> SpanStyle(c.go)
            Ink.Number -> SpanStyle(c.warn)
            Ink.Keyword -> SpanStyle(c.keyword, fontWeight = FontWeight.Bold)
            Ink.Type, Ink.Place -> SpanStyle(c.busy)
            Ink.Call -> SpanStyle(c.call)
            Ink.Removed -> SpanStyle(c.bad)
        }
        addStyle(style, m.from, m.to)
    }
}

@Composable
fun MarkdownText(source: String, modifier: Modifier = Modifier, keepLines: Boolean = false) {
    val c = LocalColors.current
    val font = mono()
    val blocks = remember(source, keepLines) { parseMarkdown(source, keepLines) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEach { b ->
            when (b) {
                is Block.Heading -> Text(
                    inline(b.text, c, font), Modifier.padding(top = if (b.level <= 2) 10.dp else 4.dp), fontWeight = FontWeight.SemiBold,
                    fontSize = when (b.level) { 1 -> 26.sp; 2 -> 21.sp; 3 -> 18.sp; else -> 16.sp }, lineHeight = when (b.level) { 1 -> 32.sp; 2 -> 27.sp; else -> 24.sp },
                )
                is Block.Paragraph -> Text(inline(b.text, c, font), lineHeight = 25.sp)
                is Block.Item -> Row(Modifier.padding(start = (b.depth * 20).dp)) {
                    Text(b.marker, Modifier.widthIn(min = 22.dp).padding(end = 8.dp), color = if (b.marker == "[x]") c.go else c.busy, fontWeight = FontWeight.SemiBold)
                    Text(inline(b.text, c, font), Modifier.weight(1f), lineHeight = 25.sp)
                }
                is Block.Quote -> Surface(color = c.busy.copy(alpha = 0.10f), contentColor = c.ink, shape = RoundedCornerShape(8.dp)) {
                    Text(inline(b.text, c, font), Modifier.fillMaxWidth().padding(14.dp), lineHeight = 25.sp)
                }
                is Block.Code -> Surface(color = c.page, contentColor = c.ink, shape = RoundedCornerShape(8.dp), border = BorderStroke(1.dp, c.line)) {
                    Column(Modifier.fillMaxWidth()) {
                        if (b.language.isNotEmpty()) Text(b.language, Modifier.padding(start = 14.dp, top = 8.dp), color = c.muted, fontSize = 13.sp)
                        Text(
                            remember(b, c) { colored(b.text, b.language, c) }, Modifier.horizontalScroll(rememberScrollState()).padding(14.dp),
                            style = codeStyle(font), softWrap = false,
                        )
                    }
                }
                is Block.Table -> Column(Modifier.border(1.dp, c.line, RoundedCornerShape(8.dp))) {
                    b.rows.forEachIndexed { i, row ->
                        if (i > 0) HorizontalDivider(color = c.line)
                        Row(Modifier.fillMaxWidth().background(if (i == 0) c.page else Color.Transparent, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { Text(inline(it, c, font), Modifier.weight(1f), fontSize = 15.sp, lineHeight = 21.sp, fontWeight = if (i == 0) FontWeight.SemiBold else null) }
                        }
                    }
                }
                Block.Rule -> HorizontalDivider(Modifier.padding(vertical = 6.dp), color = c.line)
            }
        }
    }
}

private val marks = Regex("""`([^`]+)`|\*\*(.+?)\*\*|__(.+?)__|~~(.+?)~~|!?\[([^\]]*)]\(([^)\s]+)[^)]*\)|(?<![\w*])\*([^*\s][^*]*)\*(?!\w)|(?<!\w)_([^_\s][^_]*)_(?!\w)|(https?://[^\s<>)]+)""")

private fun inline(text: String, c: Colors, font: FontFamily): AnnotatedString = buildAnnotatedString {
    fun add(s: String) {
        var at = 0
        marks.findAll(s).forEach { m ->
            append(s.substring(at, m.range.first))
            at = m.range.last + 1
            val g = m.groups
            fun url(label: String, to: String) {
                // Only web links open. Anything else is shown as plain text.
                if (to.startsWith("https://") || to.startsWith("http://"))
                    withLink(LinkAnnotation.Url(to, TextLinkStyles(SpanStyle(c.busy, textDecoration = TextDecoration.Underline)))) { append(label) }
                else append("$label ($to)")
            }
            when {
                g[1] != null -> withStyle(SpanStyle(c.call, fontFamily = font, fontFeatureSettings = "liga 0, calt 0", fontSize = 0.92.em, background = c.track.copy(alpha = 0.55f))) { append(g[1]!!.value) }
                g[2] != null || g[3] != null -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { add((g[2] ?: g[3])!!.value) }
                g[4] != null -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { add(g[4]!!.value) }
                g[6] != null -> url(g[5]!!.value, g[6]!!.value)
                g[7] != null || g[8] != null -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { add((g[7] ?: g[8])!!.value) }
                else -> url(m.value, m.value)
            }
        }
        append(s.substring(at))
    }
    add(text)
}
