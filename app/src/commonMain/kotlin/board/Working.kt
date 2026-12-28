package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

/** What agents are doing this minute, one short line each. Click a line to open the task. */
@Composable
fun Working(tasks: List<TaskView>, gutter: Dp, onOpen: (String) -> Unit) = BoxWithConstraints {
    val c = LocalColors.current
    val wide = maxWidth >= 760.dp
    val active = tasks.filter { it.task.status == Status.Running }.sortedBy { it.task.startedAt }
    Column(Modifier.padding(top = 8.dp)) {
        Text("Working on now", Modifier.padding(horizontal = gutter), color = c.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        if (active.isEmpty()) Text("No agent is working right now.", Modifier.padding(horizontal = gutter, vertical = 4.dp), fontSize = 14.sp)
        Column(Modifier.heightIn(max = if (wide) 132.dp else 84.dp).verticalScroll(rememberScrollState())) {
            active.forEach { v ->
                key(v.task.id) {
                    val t = v.task
                    val (_, color) = state(v)
                    Row(
                        Modifier.fillMaxWidth().clickable(onClickLabel = "Open task") { onOpen(t.id) }.padding(horizontal = gutter, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TaskId(t)
                        Text(plainTitle(t), Modifier.weight(1f), fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (wide) Text(t.log.lastOrNull()?.text.orEmpty(), Modifier.weight(1.5f), color = c.muted, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.width(if (wide) 90.dp else 50.dp)) { Bar(t.progress, color, c.track, 5.dp) }
                        Text("${t.progress}%", Modifier.width(36.dp), fontSize = 13.sp, lineHeight = 18.sp)
                        if (wide) Text(timeText(v).first.let { if (it == "Unknown") "no estimate" else it }, Modifier.width(84.dp), color = c.muted, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}
