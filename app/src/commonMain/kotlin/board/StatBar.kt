package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.roundToLong

private const val WINDOW_MS = 5 * 60_000L

private data class Sample(val at: Long, val tokens: Long, val cost: Double)

private fun total(v: RunView) = v.tasks.sumOf { it.task.run { inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens + cacheWrite1hTokens } }

private enum class Below { Now, Lanes, Nothing }

/** Stays at the bottom of the window. Rates come from what was reported while the page was open, over the last 5 minutes. */
@Composable
fun StatBar(client: BoardClient, board: Board, view: RunView, gutter: Dp, roomy: Boolean, onOpen: (String) -> Unit) {
    var picked by remember { mutableStateOf<Below?>(null) }
    val shown = picked ?: if (roomy) Below.Now else Below.Nothing
    val c = LocalColors.current
    val s = view.summary
    val samples = remember(view.run.id) { mutableStateListOf<Sample>() }
    LaunchedEffect(board) {
        samples.add(Sample(board.now, total(view), s.costUsd))
        while (samples.size > 2 && samples[1].at <= board.now - WINDOW_MS) samples.removeAt(0)
    }
    val first = samples.firstOrNull()
    val span = if (first == null) 0.0 else (board.now - first.at) / 60_000.0
    // Under 30 seconds a rate would swing wildly.
    fun rate(delta: Double) = if (span < 0.5) null else delta.coerceAtLeast(0.0) / span
    val tokenRate = first?.let { rate((total(view) - it.tokens).toDouble()) }
    val costRate = first?.let { rate(s.costUsd - it.cost) }
    val tasks = view.tasks.map { it.task }
    val latest = tasks.mapNotNull { t -> t.log.lastOrNull()?.let { t to it } }.maxByOrNull { it.second.at }
    val offline = client.offline != null

    Surface(color = c.panel, contentColor = c.ink) {
        Column {
            HorizontalDivider(color = c.line)
            when (shown) {
                Below.Now -> Working(view.tasks, gutter, onOpen)
                Below.Lanes -> Timeline(board.now, view.tasks, Modifier.padding(horizontal = gutter).padding(top = 8.dp))
                Below.Nothing -> {}
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(if (offline) c.bad else c.go))
                    Text(if (offline) "Not connected" else "Live", fontWeight = FontWeight.SemiBold)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(Below.Now to "Working now", Below.Lanes to "Lanes").forEach { (b, name) ->
                        FilterChip(shown == b, { picked = if (shown == b) Below.Nothing else b }, { Text(name, fontSize = 13.sp) })
                    }
                }
                Column(Modifier.width(150.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("${s.progress}% done, ${view.tasks.size - s.open} of ${view.tasks.size}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Bar(s.progress, c.go, c.track, 6.dp)
                }
                if (view.run.stopped.isNotEmpty()) Stat("Stopped", view.run.stopped, c.bad)
                else if (s.stalled) Stat("Stalled", "Nobody is working on it", c.warn)
                board.problems.forEach { Stat("Not getting through", it, c.bad) }
                if (s.stranded > 0) Stat("Stranded", "${s.stranded} task${if (s.stranded == 1) "" else "s"} with no agent left", c.bad)
                Stat("Time left", when {
                    s.open == 0 -> "finished"
                    s.leftMin == 0.0 && s.unknownTime + s.stuck > 0 -> "unknown"
                    else -> (if (s.unknownTime + s.stuck > 0) "at least " else "") + minutes(s.leftMin)
                })
                val budget = view.run.budgetUsd
                Stat("Cost", (if (s.costReported) usd(s.costUsd) + if (s.costIncomplete) " or more" else "" else "not reported") + (budget?.let { " of ${usd(it)}" } ?: ""), if (budget != null && s.costUsd > budget) c.bad else c.ink)
                if (s.costReported) Stat("Cost per hour", costRate?.let { usd(it * 60) } ?: "measuring")
                Stat("Running", "${s.running} of ${view.run.maxParallel}")
                Stat("Ready to start", "${s.ready}")
                if (total(view) > 0) {
                    Stat("Tokens in", tokens(tasks.sumOf { it.inputTokens + it.cacheReadTokens + it.cacheWriteTokens + it.cacheWrite1hTokens }))
                    Stat("Tokens out", tokens(tasks.sumOf { it.outputTokens }))
                    Stat("Tokens per minute", tokenRate?.let { tokens(it.roundToLong()) } ?: "measuring")
                }
                Stat("Last update", tasks.maxOfOrNull { it.updatedAt }?.let { seconds(board.now - it) } ?: "none yet")
                if (latest != null) Column(Modifier.widthIn(max = 420.dp)) {
                    Text("Latest from ${latest.first.agent.ifBlank { latest.first.key }}", color = c.muted, fontSize = 13.sp)
                    Text(latest.second.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun Stat(name: String, value: String, color: androidx.compose.ui.graphics.Color = LocalColors.current.ink) = Column {
    Text(name, color = LocalColors.current.muted, fontSize = 13.sp)
    Text(value, color = color, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
}

private fun seconds(ms: Long) = if (ms < 60_000) "${(ms / 1000).coerceAtLeast(0)}s ago" else "${minutes((ms / 60_000).toDouble())} ago"
