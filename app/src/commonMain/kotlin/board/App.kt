package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.ktor.http.HttpMethod
import kotlinx.coroutines.launch
import kotlinx.serialization.serializer

@Composable
fun App() = BoardTheme {
    val c = LocalColors.current
    val client = remember { BoardClient() }
    LaunchedEffect(client) { client.poll() }
    var picked by remember { mutableStateOf(recall("runs").split(",").filter { it.isNotEmpty() }.toSet()) }
    fun pick(ids: Set<String>) { picked = ids; keep("runs", ids.joinToString(",")) }
    var creating by remember { mutableStateOf(false) }
    var area by remember { mutableStateOf(recall("area")) }
    var sort by remember { mutableStateOf(Sort.entries.find { it.name == recall("sort") } ?: Sort.Next) }
    var openTask by remember { mutableStateOf(boardStart.takeIf { it.startsWith("task=") }?.removePrefix("task=")) }
    var agents by remember { mutableStateOf(boardStart == "agents") }
    val board = client.board
    val runs = board?.runs.orEmpty()
    // A picked run may have been deleted since, so fall back to showing everything.
    val on = picked.filter { id -> runs.any { it.run.id == id } }.toSet()
    // Finished runs stay out of the way until somebody picks one.
    val shown = runs.filter { it.run.id in on }.ifEmpty { runs.filterNot { it.finished } }.ifEmpty { runs }
    val run = if (shown.isEmpty()) null else combine(shown)

    CompositionLocalProvider(LocalRuns provides runs.associate { it.run.id to it.run }) { Surface(Modifier.fillMaxSize(), color = c.page, contentColor = c.ink) {
        BoxWithConstraints {
            val roomy = maxWidth >= 1000.dp && maxHeight >= 700.dp
            val gutter = if (maxWidth < 600.dp) 14.dp else 24.dp
            Column(Modifier.fillMaxSize()) {
                if (board != null) Header(client, board, shown, on, gutter, onPick = { pick(it); creating = false }, onNew = { creating = true }, onAgents = { agents = true })
                (client.offline ?: client.error)?.let { message ->
                    Row(Modifier.fillMaxWidth().background(c.bad).padding(gutter, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(message, Modifier.weight(1f), color = c.panel)
                        if (client.offline == null) TextButton({ client.error = null }) { Text("Dismiss", color = c.panel) }
                    }
                }
                if (board != null && !creating) shown.map { it.run }.let { list -> if (list.any { it.docs.isNotEmpty() }) RunDocs(client, list, Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 2.dp)) }
                when {
                    board == null -> if (client.offline == null) Text("Loading...", Modifier.padding(gutter))
                    creating || run == null -> Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(gutter)) {
                        NewRunForm(client, Modifier, first = run == null, onCancel = { creating = false }) { if (on.isNotEmpty()) pick(on + it); creating = false }
                    }
                    run.tasks.isEmpty() -> Column(Modifier.weight(1f).padding(gutter).widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("No tasks yet", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        Text("Copy this prompt into Claude Code or another agent. It will add the tasks here and keep them up to date.")
                        Button({ copyText(orchestratorPrompt(shown.first().run)) }) { Text("Copy prompt") }
                    }
                    else -> {
                        val areas = remember(run.tasks) { areas(run.tasks) }
                        // An area that is gone, or belongs to a run that is hidden now, must not hide everything.
                        val inArea = area.takeIf { a -> areas.any { it.name == a } }.orEmpty()
                        AreaBar(areas, inArea, run.tasks.size, sort, gutter, onArea = { area = it; keep("area", it) }, onSort = { sort = it; keep("sort", it.name) })
                        Columns(if (inArea.isEmpty()) run.tasks else run.tasks.filter { it.task.area == inArea }, sort, areas.map { it.name }, gutter, Modifier.weight(1f).fillMaxWidth()) { openTask = it }
                    }
                }
                if (board != null && run != null && !creating) StatBar(client, board, run, gutter, roomy) { openTask = it }
            }
            if (board != null && agents) AgentsDialog(client, board.now, onTask = { openTask = it; agents = false }) { agents = false }
            if (board != null) runs.firstNotNullOfOrNull { r -> r.tasks.find { it.task.id == openTask } }?.let { v -> TaskDialog(client, board.now, v) { openTask = null } }
        }
    } }
}

/** One slim line: which runs to show, and a menu. The numbers live at the bottom. */
@Composable
private fun Header(client: BoardClient, board: Board, shown: List<RunView>, picked: Set<String>, gutter: Dp, onPick: (Set<String>) -> Unit, onNew: () -> Unit, onAgents: () -> Unit) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    var apis by remember { mutableStateOf(false) }
    if (apis) Dialog({ apis = false }, DialogProperties()) {
        Surface(shape = RoundedCornerShape(12.dp), color = c.page, contentColor = c.ink) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Apis(board.apis)
                Button({ apis = false }) { Text("Close") }
            }
        }
    }
    CompositionLocalProvider(LocalContentColor provides c.onBand) {
        Row(Modifier.fillMaxWidth().background(c.band).padding(horizontal = gutter, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (board.runs.isEmpty()) Text("Agent board", Modifier.weight(1f).padding(vertical = 5.dp), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            else RunFilter(board.runs, picked, Modifier.weight(1f), onPick)
            TextButton(onAgents) { Text("Agents", color = LocalContentColor.current, fontWeight = FontWeight.SemiBold) }
            val finished = board.runs.filter { it.finished }
            if (finished.isNotEmpty() || board.archived.isNotEmpty()) Menu("Finished  ${finished.size + board.archived.size}") { close ->
                finished.forEach { r ->
                    DropdownMenuItem({
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text("${r.run.code}  ${r.run.name}", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (r.run.id in picked) "Showing now. Click to hide" else "${r.tasks.size} task${if (r.tasks.size == 1) "" else "s"}", color = c.muted, fontSize = 13.sp)
                        }
                    }, { onPick(if (r.run.id in picked) picked - r.run.id else setOf(r.run.id)); close() })
                }
                if (board.archived.isNotEmpty()) HorizontalDivider(color = c.line)
                board.archived.forEach { a ->
                    DropdownMenuItem({
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text("${a.code}  ${a.name}", color = c.muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("Put away, ${a.tasks} tasks. Click to bring back", color = c.muted, fontSize = 13.sp)
                        }
                    }, { scope.launch { client.send(HttpMethod.Post, "/api/archive/${a.id}/restore", "{}") }; close() })
                }
            }
            Menu("More") { close ->
                var sure by remember { mutableStateOf<String?>(null) }
                DropdownMenuItem({ Text("New run") }, { onNew(); close() })
                DropdownMenuItem({ Text("APIs agents can use") }, { apis = true; close() })
                shown.forEach { (run) ->
                    HorizontalDivider(color = c.line)
                    DropdownMenuItem({ Text("Copy prompt for ${run.code}") }, { copyText(orchestratorPrompt(run)); close() })
                    // Stopping keeps anything new from starting. Agents that are working are told and finish what they hold.
                    if (shown.find { it.run.id == run.id }?.finished == true) DropdownMenuItem({ Text("Put ${run.code} away") }, { scope.launch { client.send(HttpMethod.Post, "/api/runs/${run.id}/archive", "{}") }; close() })
                    if (run.stopped.isEmpty()) DropdownMenuItem({ Text("Stop ${run.code}: start nothing new") }, { scope.launch { client.send(HttpMethod.Post, "/api/runs/${run.id}/stop", """{"reason":"Stopped by you on the board","by":"You"}""") }; close() })
                    else DropdownMenuItem({ Text("Let ${run.code} go on", color = c.go) }, { scope.launch { client.send(HttpMethod.Post, "/api/runs/${run.id}/resume", "{}") }; close() })
                    DropdownMenuItem({ Text(if (sure == run.id) "Yes, delete ${run.code} and its tasks" else "Delete ${run.code}", color = c.bad) }, {
                        if (sure == run.id) { scope.launch { client.send(HttpMethod.Delete, "/api/runs/${run.id}") }; close() } else sure = run.id
                    })
                }
            }
        }
    }
}

@Composable
private fun Menu(label: String, items: @Composable ColumnScope.(close: () -> Unit) -> Unit) = Box {
    val c = LocalColors.current
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.height(30.dp), shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(horizontal = 12.dp), border = BorderStroke(1.dp, c.onBand.copy(alpha = 0.5f)), colors = ButtonDefaults.outlinedButtonColors(contentColor = c.onBand)) { Text(label, fontSize = 13.sp) }
    DropdownMenu(open, { open = false }, containerColor = c.panel) {
        CompositionLocalProvider(LocalContentColor provides c.ink) { items { open = false } }
    }
}

@Composable
fun Bar(percent: Int, color: Color, track: Color, height: Dp) {
    Box(
        Modifier.fillMaxWidth().height(height).clip(CircleShape).background(track)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(percent / 100f, 0f..1f) },
    ) { Box(Modifier.fillMaxWidth(percent / 100f).fillMaxHeight().clip(CircleShape).background(color)) }
}

@Composable
fun Panel(content: @Composable ColumnScope.() -> Unit) {
    val c = LocalColors.current
    Surface(shape = RoundedCornerShape(10.dp), color = c.panel, contentColor = c.ink, border = BorderStroke(1.dp, c.line)) {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

/** The one line that says where a task stands, and its color. */
@Composable
fun state(v: TaskView): Pair<String, Color> {
    val c = LocalColors.current
    return when (v.task.status) {
        Status.Queued -> when (v.ready.state) {
            Ready.Ready -> "Ready to start" to c.go
            Ready.Blocked -> "Blocked" to c.bad
            else -> "Waiting" to c.muted
        }
        Status.Running -> when {
            v.quietMin == null -> "Running" to c.busy
            v.stranded.isNotEmpty() -> "Stranded: nobody can carry on" to c.bad
            v.session?.state == SessionState.Ended -> "Agent gone" to c.bad
            // Its session is busy, so it is alive and only forgot to report.
            v.session?.state == SessionState.Working -> (if (v.quietMin!! >= CHECK_AFTER_MIN) "Checked: working${v.session!!.helpersWorking.let { if (it > 0) " through $it helper${if (it == 1) "" else "s"}" else "" }}, no report for ${minutes(v.quietMin!!.toDouble())}" else "No report for ${minutes(v.quietMin!!.toDouble())}") to c.warn
            // After half an hour of silence the agent itself was looked at, and it is not doing anything.
            v.quietMin!! >= CHECK_AFTER_MIN && v.session != null && v.session!!.idleMin >= CHECK_AFTER_MIN -> "Checked: not working for ${minutes(v.session!!.idleMin.toDouble())}" to c.bad
            v.quietMin!! >= CHECK_AFTER_MIN && v.session == null -> "Silent for ${minutes(v.quietMin!!.toDouble())}, agent unknown" to c.bad
            else -> "Quiet for ${minutes(v.quietMin!!.toDouble())}" to c.warn
        }
        Status.Review -> "Needs you" to c.warn
        Status.Done -> "Done" to c.go
        Status.Failed -> "Failed" to c.bad
        Status.Cancelled -> "Cancelled" to c.muted
    }
}

fun timeText(v: TaskView): Pair<String, String> {
    val left = v.left
    return when (v.task.status) {
        Status.Done -> (v.task.startedAt?.let { minutes((v.task.finishedAt!! - it) / 60_000.0) } ?: "-") to "taken"
        Status.Failed, Status.Cancelled -> "-" to ""
        Status.Review -> "Unknown" to "up to you"
        Status.Running -> when {
            left == null -> "Unknown" to "no estimate"
            left.overdue -> "Over time" to left.basis
            else -> minutes(left.minutes) + " left" to left.basis
        }
        Status.Queued -> (left?.let { minutes(it.minutes) } ?: "Unknown") to
            (v.startsInMin?.takeIf { it > 0 }?.let { "in ${minutes(it)} or later" } ?: if (left == null) "no estimate" else left.basis)
    }
}

@Composable
private fun Apis(apis: List<ApiStatus>) {
    val c = LocalColors.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("APIs agents can use", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Panel {
            apis.forEachIndexed { i, a ->
                if (i > 0) HorizontalDivider(color = c.line)
                Column(Modifier.padding(14.dp)) {
                    Row {
                        Text(a.def.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                        Text(if (a.ok) "Available" else "Not available", color = if (a.ok) c.go else c.bad, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Text("${a.def.id}: ${a.detail}", color = c.muted, fontSize = 14.sp)
                    if (a.def.note.isNotBlank()) Text(a.def.note, color = c.muted, fontSize = 14.sp)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NewRunForm(client: BoardClient, modifier: Modifier, first: Boolean, onCancel: () -> Unit, onCreated: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var goal by remember { mutableStateOf("") }
    var budget by remember { mutableStateOf("") }
    var agents by remember { mutableStateOf("3") }
    val budgetOk = budget.isBlank() || budget.toDoubleOrNull()?.let { it >= 0 && it.isFinite() } == true
    val agentsOk = agents.toIntOrNull() in 1..100
    fun create(path: String, json: String) = scope.launch {
        client.send(HttpMethod.Post, path, json)?.let { onCreated(boardJson.decodeFromString(serializer<Run>(), it).id) }
    }
    Column(modifier.widthIn(max = 720.dp)) {
        Panel {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("What do you want built?", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
                OutlinedTextField(goal, { goal = it }, Modifier.fillMaxWidth(), label = { Text("Goal, in your own words") }, minLines = 3)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(budget, { budget = it }, Modifier.weight(1f), label = { Text("Budget in USD") }, isError = !budgetOk, singleLine = true)
                    OutlinedTextField(agents, { agents = it }, Modifier.weight(1f), label = { Text("Agents at once") }, isError = !agentsOk, singleLine = true)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        { create("/api/runs", requestJson.encodeToString(serializer<NewRun>(), NewRun(name, goal, budget.toDoubleOrNull(), agents.toInt()))) },
                        enabled = name.isNotBlank() && budgetOk && agentsOk,
                    ) { Text("Create run") }
                    OutlinedButton({ create("/api/example", "{}") }) { Text("Show me an example") }
                    if (!first) TextButton(onCancel) { Text("Cancel") }
                }
            }
        }
    }
}
