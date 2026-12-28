package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

/** Every run by id, so a task can show which one it belongs to. */
val LocalRuns = compositionLocalOf<Map<String, Run>> { emptyMap() }

/** The id people and agents use for a task, like MC-T19. */
fun shortId(t: Task, run: Run?) = (run?.code?.ifBlank { null } ?: t.runId) + "-" + t.key.uppercase()

/** Many titles repeat the key ("T19: ..."). The id already says it. */
fun plainTitle(t: Task) = if (t.title.startsWith(t.key + ":", ignoreCase = true)) t.title.drop(t.key.length + 1).trim().ifEmpty { t.title } else t.title

/** Each run keeps its color. The letters are what identify it, the color only helps the eye. */
@Composable
fun runColor(runId: String): Color {
    val c = LocalColors.current
    val hues = listOf(c.call, c.keyword, c.teal, c.gold)
    return hues[(LocalRuns.current.values.sortedBy { it.createdAt }.indexOfFirst { it.id == runId }.coerceAtLeast(0)) % hues.size]
}

@Composable
fun TaskId(t: Task, modifier: Modifier = Modifier) {
    val color = runColor(t.runId)
    Text(
        shortId(t, LocalRuns.current[t.runId]), modifier.background(color.copy(alpha = 0.14f), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
        color = color, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** Pick which runs to show. Nothing picked means all unfinished ones. Finished runs only appear here while picked, after the others. */
@Composable
fun RunFilter(runs: List<RunView>, picked: Set<String>, modifier: Modifier, onPick: (Set<String>) -> Unit) {
    val active = runs.filterNot { it.finished }
    val buttons = active + runs.filter { it.finished && it.run.id in picked }
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (active.isEmpty()) Pick(picked.isEmpty(), "All", "everything is finished") { onPick(emptySet()) }
        else if (buttons.size > 1) Pick(picked.isEmpty(), "All active", "${active.size} run${if (active.size == 1) "" else "s"}") { onPick(emptySet()) }
        buttons.forEach { r ->
            key(r.run.id) {
                val you = r.tasks.count { it.task.status == Status.Review || it.task.status == Status.Failed }
                val doing = when {
                    r.tasks.isEmpty() -> "no tasks yet"
                    r.finished -> "finished"
                    else -> listOfNotNull("${r.summary.progress}%", "${r.summary.running} working", if (you > 0) "$you need${if (you == 1) "s" else ""} you" else null).joinToString(", ")
                }
                Pick(r.run.id in picked, "${r.run.code}  ${r.run.name}", doing) {
                    val next = if (r.run.id in picked) picked - r.run.id else picked + r.run.id
                    onPick(if (active.size > 1 && next == active.map { it.run.id }.toSet()) emptySet() else next)
                }
            }
        }
    }
}

@Composable
private fun Pick(on: Boolean, name: String, doing: String, onClick: () -> Unit) {
    val c = LocalColors.current
    Surface(
        onClick, Modifier.semantics { selected = on; role = Role.Checkbox }, shape = RoundedCornerShape(8.dp),
        color = if (on) c.onBand else Color.Transparent, contentColor = if (on) c.band else c.onBand,
        border = BorderStroke(1.dp, c.onBand.copy(alpha = if (on) 1f else 0.5f)),
    ) {
        Column(Modifier.widthIn(max = 290.dp).padding(horizontal = 12.dp, vertical = 4.dp)) {
            Text(name, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(doing, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1)
        }
    }
}
