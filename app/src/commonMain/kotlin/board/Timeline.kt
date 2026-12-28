package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

/** Puts tasks that overlap in time on separate rows, so an agent name shared by several workers stays readable. */
private fun rows(tasks: List<TaskView>, now: Long): List<List<TaskView>> {
    val rows = mutableListOf<MutableList<TaskView>>()
    tasks.sortedBy { it.task.startedAt }.forEach { v ->
        val row = rows.find { (it.last().task.finishedAt ?: now) <= v.task.startedAt!! }
        if (row != null) row.add(v) else rows.add(mutableListOf(v))
    }
    return rows
}

/** Swim lanes over time: one lane per agent, one bar per task, growing while the task runs. Busy agents come first. */
@Composable
fun Timeline(now: Long, tasks: List<TaskView>, modifier: Modifier = Modifier) {
    val c = LocalColors.current
    val started = tasks.filter { it.task.startedAt != null }
    if (started.isEmpty()) {
        Text("Agent lanes show up here when the first task starts.", modifier, color = c.muted, fontSize = 14.sp)
        return
    }
    val runs = LocalRuns.current
    val many = started.distinctBy { it.task.runId }.size > 1
    val busy = started.any { it.task.finishedAt == null }
    val from = started.minOf { it.task.startedAt!! }
    val to = maxOf(from + 60_000, if (busy) now else started.maxOf { it.task.finishedAt!! })
    val lanes = started.groupBy { it.task.agent.ifBlank { "No agent name" } + if (many) " (${runs[it.task.runId]?.code})" else "" }.toList()
        .sortedWith(compareBy({ (_, l) -> l.none { it.task.finishedAt == null } }, { (_, l) -> l.minOf { it.task.startedAt!! } }))
    Column(modifier) {
        Row {
            Spacer(Modifier.width(150.dp))
            Text(ago(now, from), Modifier.weight(1f), color = c.muted, fontSize = 13.sp)
            Text(if (busy) "now" else ago(now, to), color = c.muted, fontSize = 13.sp)
        }
        Column(Modifier.heightIn(max = 110.dp).verticalScroll(rememberScrollState())) {
            lanes.forEach { (agent, mine) ->
                rows(mine, now).forEachIndexed { i, row ->
                    Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (i == 0) agent else "", Modifier.width(150.dp).padding(end = 10.dp), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        BoxWithConstraints(Modifier.weight(1f).height(22.dp).clip(RoundedCornerShape(4.dp)).background(c.track.copy(alpha = 0.45f))) {
                            val full = maxWidth
                            row.forEach { v ->
                                key(v.task.id) {
                                    val t = v.task
                                    val x = full * ((t.startedAt!! - from).toFloat() / (to - from))
                                    val w = full * (((t.finishedAt ?: now) - t.startedAt!!).coerceAtLeast(0).toFloat() / (to - from))
                                    val (label, color) = state(v)
                                    Box(
                                        Modifier.offset(x = x.coerceAtMost(full - 6.dp)).width((w - 2.dp).coerceAtLeast(6.dp)).fillMaxHeight()
                                            .clip(RoundedCornerShape(4.dp)).background(color),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        if (w > 44.dp) Text(
                                            if (t.status == Status.Running) "${t.key} ${t.progress}%" else if (t.status == Status.Done) t.key else "${t.key} ${label.lowercase()}",
                                            Modifier.padding(horizontal = 6.dp), color = c.panel, fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
