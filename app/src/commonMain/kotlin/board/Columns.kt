package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

private enum class Stage(val label: String, val empty: String) {
    ToDo("To do", "Nothing left to start"),
    Doing("In progress", "No agent is working right now"),
    You("Needs you", "Nothing needs you"),
    Done("Done", "Nothing finished yet"),
}

private fun stage(v: TaskView) = when (v.task.status) {
    Status.Queued -> Stage.ToDo
    Status.Running -> Stage.Doing
    Status.Review, Status.Failed -> Stage.You
    Status.Done, Status.Cancelled -> Stage.Done
}

/** In the order they get picked up, longest running first, newest finished first. */
private fun sorted(stage: Stage, tasks: List<TaskView>) = tasks.filter { stage(it) == stage }.let { mine ->
    when (stage) {
        Stage.ToDo -> mine.sortedWith(compareBy({ it.order == null }, { it.ready.state != Ready.Ready }, { it.order }))
        Stage.Doing, Stage.You -> mine.sortedBy { it.task.startedAt ?: Long.MAX_VALUE }
        Stage.Done -> mine.sortedByDescending { it.task.finishedAt ?: 0 }
    }
}

/** The board: four columns, tasks move left to right. Each column scrolls by itself. Done is folded to a strip unless opened, or unless nothing else is left. */
@Composable
fun Columns(tasks: List<TaskView>, sort: Sort, areas: List<String>, gutter: Dp, modifier: Modifier, onOpen: (String) -> Unit) = BoxWithConstraints(modifier) {
    val c = LocalColors.current
    var showDone by remember { mutableStateOf(recall("done") == "open") }
    if (maxWidth >= 760.dp) {
        Surface(Modifier.fillMaxSize().padding(horizontal = gutter, vertical = 14.dp), shape = RoundedCornerShape(10.dp), color = c.track.copy(alpha = 0.35f), contentColor = c.ink, border = BorderStroke(1.dp, c.edge)) {
            Row {
                Stage.entries.forEachIndexed { i, s ->
                    if (i > 0) VerticalDivider(color = c.edge)
                    val mine = sortTasks(sorted(s, tasks), sort, areas)
                    val onlyDone = mine.size == tasks.size
                    fun fold(open: Boolean) { showDone = open; keep("done", if (open) "open" else "") }
                    if (s == Stage.Done && !showDone && !onlyDone) Column(
                        Modifier.width(76.dp).fillMaxHeight().clickable(onClickLabel = "Show finished tasks", role = Role.Button) { fold(true) }.padding(vertical = 11.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(s.label, fontWeight = FontWeight.SemiBold)
                        Text("${mine.size}", color = c.go, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Text("Show", color = c.muted, fontSize = 13.sp)
                    } else Column(Modifier.weight(1f).fillMaxHeight()) {
                        Row {
                            Text(
                                "${s.label}  ${mine.size}", Modifier.weight(1f).padding(horizontal = 14.dp, vertical = 11.dp), fontWeight = FontWeight.SemiBold,
                                color = if (s == Stage.You && mine.isNotEmpty()) c.warn else c.ink,
                            )
                            if (s == Stage.ToDo && sort == Sort.Next && mine.size > 1) Text("Next at the top", Modifier.align(Alignment.CenterVertically).padding(horizontal = 14.dp), color = c.muted, fontSize = 13.sp)
                            if (s == Stage.Done && !onlyDone) Text("Hide", Modifier.align(Alignment.CenterVertically).clickable(role = Role.Button) { fold(false) }.padding(horizontal = 14.dp, vertical = 8.dp), color = c.muted, fontSize = 13.sp)
                        }
                        HorizontalDivider(color = c.edge)
                        Cards(s, mine, sort, PaddingValues(10.dp), onOpen)
                    }
                }
            }
        }
    } else {
        var picked by remember { mutableStateOf<Stage?>(null) }
        // Start on whatever matters most, then stay where the person put it.
        val first = remember { listOf(Stage.You, Stage.Doing, Stage.ToDo, Stage.Done).first { s -> s == Stage.Done || tasks.any { stage(it) == s } } }
        val s = picked ?: first
        Column {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stage.entries.forEach { e -> FilterChip(s == e, { picked = e }, { Text("${e.label}  ${tasks.count { stage(it) == e }}") }) }
            }
            key(s) { Cards(s, sortTasks(sorted(s, tasks), sort, areas), sort, PaddingValues(start = gutter, end = gutter, bottom = 16.dp), onOpen) }
        }
    }
}

@Composable
private fun Cards(stage: Stage, tasks: List<TaskView>, sort: Sort, padding: PaddingValues, onOpen: (String) -> Unit) {
    if (tasks.isEmpty()) Text(stage.empty, Modifier.padding(padding).padding(4.dp), color = LocalColors.current.muted, fontSize = 14.sp)
    else {
    val list = rememberLazyListState()
    // At the top, stay at the top when another card takes first place. Otherwise the list follows the old first card and hides the new one.
    remember(tasks.first().task.id, sort) { Snapshot.withoutReadObservation { if (list.firstVisibleItemIndex == 0) list.requestScrollToItem(0) } }
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tasks.forEachIndexed { i, v ->
            val area = v.task.area.ifEmpty { "No area" }
            if (sort == Sort.Area && (i == 0 || tasks[i - 1].task.area != v.task.area)) item("area $area") {
                Text(area, Modifier.padding(start = 4.dp, top = if (i == 0) 0.dp else 8.dp).semantics { heading() }, color = LocalColors.current.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            item(v.task.id) { Card(v) { onOpen(v.task.id) } }
        }
    }
    }
}

/** Where a task is in its run's queue. */
fun place(order: Int) = if (order == 1) "Next" else "#$order"

@Composable
private fun Card(v: TaskView, onClick: () -> Unit) {
    val c = LocalColors.current
    val t = v.task
    val (label, color) = state(v)
    Surface(onClick, Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp), color = c.panel, contentColor = c.ink, border = BorderStroke(1.dp, if (stage(v) == Stage.You) color else c.line)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TaskId(t, Modifier.weight(1f, fill = false))
                if (t.area.isNotEmpty()) Text(t.area, color = c.muted, fontSize = 13.sp, maxLines = 1)
                if (t.status == Status.Queued) {
                    if (t.priority != Priority.Normal) Text(t.priority.name, color = if (t.priority == Priority.High) c.warn else c.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Spacer(Modifier.weight(0.01f))
                    v.order?.let { Text(place(it), color = if (it == 1) c.go else c.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
                }
            }
            Text(plainTitle(t), fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis)
            // One line that answers "what is happening with this?"
            val note = when (t.status) {
                Status.Queued -> if (v.ready.state == Ready.Ready) "" else v.ready.reason
                Status.Review -> t.ask
                Status.Running, Status.Failed -> t.log.lastOrNull()?.text.orEmpty()
                else -> ""
            }
            if (note.isNotBlank()) Text(note, color = if (t.status == Status.Queued) c.muted else c.ink, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            v.liftedBy?.let { Text("Moved up, $it needs it", color = c.warn, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (t.status == Status.Running) Bar(t.progress, color, c.track, 5.dp)
            val time = timeText(v).let { (time, more) -> if (time == "Unknown" || time == "-") "" else if (t.status == Status.Done) "took $time" else time }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (t.status != Status.Done) Text(if (t.status == Status.Running && v.quietMin == null) "${t.progress}%" else label, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                if (time.isNotEmpty()) Text(time, color = c.muted, fontSize = 13.sp, maxLines = 1)
                Text(t.agent, Modifier.weight(1f), color = c.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    }
}
