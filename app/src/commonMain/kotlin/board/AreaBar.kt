package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

/** How far each part of the project is, to compare them and to show only one, and how the cards are sorted. */
@Composable
fun AreaBar(areas: List<AreaView>, picked: String, all: Int, sort: Sort, gutter: Dp, onArea: (String) -> Unit, onSort: (Sort) -> Unit) {
    val c = LocalColors.current
    Row(Modifier.fillMaxWidth().padding(start = gutter, end = gutter, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (areas.isNotEmpty()) Area("All areas", null, "$all tasks", picked.isEmpty(), 0) { onArea("") }
            areas.forEach { a ->
                key(a.name) {
                    val note = if (a.left == 0) "all ${a.total} done" else "${a.done} of ${a.total} done" + if (a.running > 0) ", ${a.running} working" else ""
                    Area(a.name, "${a.progress}%", note, picked == a.name, a.progress) { onArea(if (picked == a.name) "" else a.name) }
                }
            }
        }
        Box {
            var open by remember { mutableStateOf(false) }
            OutlinedButton({ open = true }, shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(horizontal = 12.dp), border = BorderStroke(1.dp, c.edge), colors = ButtonDefaults.outlinedButtonColors(contentColor = c.ink)) {
                Text("Sort: ${sort.label}", fontSize = 13.sp, maxLines = 1)
            }
            DropdownMenu(open, { open = false }, containerColor = c.panel) {
                Sort.entries.filter { it != Sort.Area || areas.isNotEmpty() }.forEach { s ->
                    DropdownMenuItem({ Text(s.label, color = c.ink, fontWeight = if (s == sort) FontWeight.SemiBold else FontWeight.Normal) }, { onSort(s); open = false }, Modifier.semantics { selected = s == sort },
                        trailingIcon = { if (s == sort) Text("Now", color = c.muted, fontSize = 13.sp) })
                }
            }
        }
    }
}

@Composable
private fun Area(name: String, percent: String?, note: String, on: Boolean, progress: Int, onClick: () -> Unit) {
    val c = LocalColors.current
    Surface(onClick, Modifier.semantics { selected = on; role = Role.RadioButton }, shape = RoundedCornerShape(8.dp), color = c.panel, contentColor = c.ink, border = BorderStroke(if (on) 2.dp else 1.dp, if (on) c.busy else c.line)) {
        Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 120.dp).padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (percent != null) Text(percent, color = if (progress == 100) c.go else c.busy, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
            if (percent != null) Bar(progress, if (progress == 100) c.go else c.busy, c.track, 4.dp)
            Text(note, color = c.muted, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1)
        }
    }
}
