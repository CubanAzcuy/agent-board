package board

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.ktor.http.HttpMethod
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.serializer

/** One task, laid out like an issue page: the work on the left, the facts on the right. It keeps updating while open. */
@Composable
fun TaskDialog(client: BoardClient, now: Long, v: TaskView, onClose: () -> Unit) {
    val c = LocalColors.current
    val t = v.task
    val (label, color) = state(v)
    var doc by remember(t.id) { mutableStateOf<Doc?>(null) }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 1120.dp).fillMaxWidth().fillMaxHeight(0.94f), shape = RoundedCornerShape(12.dp), color = c.panel, contentColor = c.ink, border = BorderStroke(1.dp, c.line)) {
            BoxWithConstraints {
                val wide = maxWidth >= 820.dp
                Column {
                    Row(Modifier.padding(start = 24.dp, end = 16.dp, top = 14.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                TaskId(t)
                                Text(label, color = color, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(plainTitle(t), fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Button(onClose) { Text("Close") }
                    }
                    HorizontalDivider(color = c.line)
                    if (wide) Row(Modifier.weight(1f)) {
                        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) { Work(client, now, t) { doc = it }; Agents(client, now, v) }
                        VerticalDivider(color = c.line)
                        Column(Modifier.width(270.dp).fillMaxHeight().background(c.page.copy(alpha = 0.6f)).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { Facts(client, now, v) }
                    } else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Work(client, now, t) { doc = it }
                        Agents(client, now, v)
                        HorizontalDivider(color = c.line)
                        Facts(client, now, v)
                    }
                }
            }
        }
    }
    doc?.let { Reader(it) { doc = null } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Work(client: BoardClient, now: Long, t: Task, onRead: (Doc) -> Unit) {
    val c = LocalColors.current
    val uri = LocalUriHandler.current
    if (t.status == Status.Review) Answer(client, t)
    if (t.status == Status.Running || t.status == Status.Failed) t.log.lastOrNull()?.let { last ->
        Section(if (t.status == Status.Running) "Doing now" else "What went wrong") {
            Text(last.text)
            Text(ago(now, last.at), color = c.muted, fontSize = 13.sp)
        }
    }
    if (t.info.isNotBlank()) Section("Description") { MarkdownText(t.info, keepLines = true) }
    if (t.files.isNotEmpty()) Section("Files to look at") {
        t.files.forEachIndexed { i, f -> key(f) { ListedFile(client, t, i, f, onRead) } }
    }
    Section("The work") {
        if (t.result.isBlank() && t.links.isEmpty() && t.images.isEmpty()) Text(if (t.status == Status.Queued) "Not started yet." else if (t.files.isEmpty()) "The agent hasn't attached anything to look at." else "See the files above.", color = c.muted)
        if (t.links.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            t.links.forEach { l -> OutlinedButton({ uri.openUri(l.url) }) { Text("Open ${l.label}") } }
        }
        if (t.images.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            t.images.forEach { name -> key(name) { Picture(client, t, name) } }
        }
        if (t.result.isNotBlank()) {
            SelectionContainer { MarkdownText(t.result, keepLines = true) }
            OutlinedButton({ onRead(Doc(t.title, "", t.result, "md")) }) { Text("Open full size") }
        }
    }
    if (t.log.isNotEmpty()) Section("Activity") {
        t.log.takeLast(20).asReversed().forEach {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(ago(now, it.at), Modifier.width(78.dp), color = c.muted, fontSize = 14.sp, lineHeight = 21.sp)
                Text(it.text, Modifier.weight(1f), fontSize = 15.sp, lineHeight = 21.sp)
            }
        }
    }
}

private fun patch(status: Status, note: String) =
    requestJson.encodeToString(serializer<TaskPatch>(), TaskPatch(status = status, log = "You: $note"))

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Answer(client: BoardClient, t: Task) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    var reply by remember(t.id) { mutableStateOf("") }
    val hasWork = t.result.isNotBlank() || t.links.isNotEmpty() || t.images.isNotEmpty() || t.files.isNotEmpty()
    fun send(status: Status, note: String) {
        scope.launch { if (client.send(HttpMethod.Patch, "/api/tasks/${t.id}", patch(status, reply.trim().ifEmpty { note })) != null) reply = "" }
    }
    Surface(shape = RoundedCornerShape(10.dp), color = c.warn.copy(alpha = 0.10f), contentColor = c.ink, border = BorderStroke(1.dp, c.warn)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("What it needs from you", color = c.warn, fontWeight = FontWeight.SemiBold)
            Text(t.ask.ifBlank { "The agent didn't say. Reply below to ask it." })
            if (t.options.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                t.options.forEach { o -> FilterChip(reply == o, { reply = o }, { Text(o, Modifier.padding(vertical = 8.dp)) }) }
            }
            OutlinedTextField(reply, { reply = it }, Modifier.fillMaxWidth(), label = { Text("Your answer") }, minLines = 2)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ send(Status.Running, if (hasWork) "Please keep working on this." else "What do you need from me? Attach the work so I can check it.") }) {
                    Text(if (reply.isNotBlank()) "Send answer" else if (hasWork) "Tell it to carry on" else "Ask it to show the work")
                }
                OutlinedButton({ send(Status.Done, "Approved.") }) { Text("Approve as done") }
            }
            Text("The agent sees this the next time it checks the board.", color = c.muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Facts(client: BoardClient, now: Long, v: TaskView) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    val t = v.task
    val run = LocalRuns.current[t.runId]
    val (label, color) = state(v)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$label  ${t.progress}%", color = color, fontWeight = FontWeight.SemiBold)
        Bar(t.progress, color, c.track, 6.dp)
    }
    if (t.status == Status.Queued) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Priority", color = c.muted, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Priority.entries.forEach { p ->
                    FilterChip(t.priority == p, { scope.launch { client.send(HttpMethod.Patch, "/api/tasks/${t.id}", requestJson.encodeToString(serializer<TaskPatch>(), TaskPatch(priority = p))) } }, { Text(p.name) })
                }
            }
        }
        v.order?.let { Fact("Place in line", (if (it == 1) "Next to be picked up" else "Number $it") + (v.liftedBy?.let { key -> ", moved up because $key needs it" } ?: "")) }
        Fact("Can it start?", v.ready.reason)
    }
    if (v.stranded.isNotEmpty()) Fact("Stranded", v.stranded + ". Put it back in To do so another agent takes it, or cancel it.")
    Fact("Agent", t.agent.ifBlank { "Nobody yet" })
    if (t.model.isNotBlank()) Fact("Model", t.model)
    val (time, note) = timeText(v)
    if (time != "-") Fact("Time", if (note.isEmpty()) time else "$time, $note")
    if (t.status != Status.Queued) Fact("Cost", taskCost(t))
    if (t.inputTokens + t.outputTokens + t.cacheReadTokens + t.cacheWriteTokens + t.cacheWrite1hTokens > 0)
        Fact("Tokens", "${tokens(t.inputTokens + t.cacheReadTokens + t.cacheWriteTokens + t.cacheWrite1hTokens)} in, ${tokens(t.outputTokens)} out")
    v.session?.let { s ->
        val state = when (s.state) {
            SessionState.Working -> "working now"
            SessionState.Idle -> "idle for ${minutes(s.idleMin.toDouble())}"
            SessionState.Ended -> "closed, nobody is working on this"
        }
        Fact("Agent", s.name + if (s.place.isNotEmpty()) ", ${s.place}" else "")
        Fact("Session", state + if (s.openTasks > 1) ", has ${s.openTasks} open tasks" else "")
        if (s.contextTokens > 0) Fact("Context", (if (s.baseTokens > 0) "began with ${tokens(s.baseTokens)}, now " else "") + "${tokens(s.contextTokens)} tokens carried along" + if (s.contextTokens >= LARGE_CONTEXT) ". Large: every turn rereads it, a fresh session would be cheaper" else "")
        if (v.ownReview) Fact("Review", "Done by the session that did the work, so not a second pair of eyes")
        val cost = s.costUsd?.let { usd(it) + if (s.costIncomplete) " or more" else "" } ?: "price unknown"
        if (s.inputTokens + s.outputTokens > 0) Fact("Session used", "$cost, ${tokens(s.inputTokens)} in, ${tokens(s.outputTokens)} out, for all its work")
    }
    if (t.deps.isNotEmpty()) Fact("Comes after", t.deps.joinToString())
    if (t.needs.isNotEmpty()) Fact("Uses", t.needs.joinToString())
    Fact("Updated", ago(now, t.updatedAt))
    LocalRuns.current[t.runId]?.let { Fact("Run", "${it.code}, ${it.name}") }
    TextButton({ copyText(shortId(t, run)) }, contentPadding = PaddingValues(0.dp)) { Text("Copy id ${shortId(t, run)}") }
    fun move(status: Status, words: String) { scope.launch { client.send(HttpMethod.Patch, "/api/tasks/${t.id}", patch(status, words)) } }
    when (t.status) {
        Status.Failed, Status.Cancelled -> Button({ move(Status.Queued, "Try this again.") }) { Text("Queue again") }
        Status.Running -> OutlinedButton({ move(Status.Queued, "Put this back in the queue.") }) { Text("Put back in To do") }
        else -> {}
    }
    if (t.status in listOf(Status.Queued, Status.Running, Status.Review)) OutlinedButton({ move(Status.Cancelled, "Cancelled.") }) { Text("Cancel task") }
}

/** Who is on the task, how much each began with and carries now, what each was told, and a look at what it is doing. */
@Composable
private fun Agents(client: BoardClient, now: Long, v: TaskView) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    // Asked again when the task or its session reports, so it stays current while the task is open.
    var asked by remember(v.task.id) { mutableStateOf(0) }
    val agents by produceState<List<AgentView>>(emptyList(), v.task.id, v.task.updatedAt, v.session?.contextTokens, v.session?.idleMin, asked) {
        if (v.session != null || v.task.startedAt != null) client.fetch("/api/tasks/${v.task.id}/agents")?.let { value = boardJson.decodeFromString(serializer<List<AgentView>>(), it) }
    }
    if (agents.isEmpty()) return
    Section("Agents on this task") {
        agents.forEach { a -> key(a.session.id) { AgentCard(client, now, a, agents.any { it.helper }, v.task.id) { asked++ } } }
    }
}

/** All the agents there are, to look into one or write to it without knowing which task it is on. */
@Composable
fun AgentsDialog(client: BoardClient, now: Long, onTask: (String) -> Unit, onClose: () -> Unit) {
    val c = LocalColors.current
    var asked by remember { mutableStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    val agents by produceState<List<AgentView>>(emptyList(), asked) {
        while (true) {
            client.fetch("/api/agents")?.let { value = boardJson.decodeFromString(serializer<List<AgentView>>(), it); loaded = true }
            delay(5000)
        }
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 860.dp).fillMaxWidth().fillMaxHeight(0.94f), shape = RoundedCornerShape(12.dp), color = c.panel, contentColor = c.ink, border = BorderStroke(1.dp, c.line)) {
            Column {
                Row(Modifier.padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Agents", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        val mains = agents.filter { !it.helper }
                        Text(if (!loaded) "Loading..." else "${mains.count { it.session.state == SessionState.Working }} working, ${mains.count { it.session.state == SessionState.Idle }} idle, ${agents.count { it.helper }} helpers at work", color = c.muted, fontSize = 14.sp)
                    }
                    Button(onClose) { Text("Close") }
                }
                HorizontalDivider(color = c.line)
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (loaded && agents.isEmpty()) Text("No session has reported in the last two days. A session shows up here after it finishes a step.", color = c.muted)
                    agents.forEach { a ->
                        key(a.session.id) {
                            // A helper sits under the session that started it.
                            Box(Modifier.padding(start = if (a.helper) 18.dp else 0.dp)) { AgentCard(client, now, a, a.session.helpersWorking > 0, "", onTask) { asked++ } }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentCard(client: BoardClient, now: Long, a: AgentView, orchestrator: Boolean, task: String, onTask: ((String) -> Unit)? = null, onChanged: () -> Unit) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    run {
        run {
            val s = a.session
            var tail by remember(s.id) { mutableStateOf<String?>(null) }
            var whole by remember(s.id) { mutableStateOf(false) }
            var words by remember(s.id) { mutableStateOf("") }
            var sent by remember(s.id) { mutableStateOf(0) }
            Column(Modifier.fillMaxWidth().border(1.dp, c.line, RoundedCornerShape(8.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val state = when (s.state) {
                    SessionState.Working -> "working now" to c.busy
                    SessionState.Idle -> "idle for ${minutes(s.idleMin.toDouble())}" to c.warn
                    SessionState.Ended -> "finished" to c.muted
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.Center) {
                    // The same name as its mailbox when it has one, then where it works: project and branch.
                    Text((if (a.helper) "Helper " else if (orchestrator || s.helpersWorking > 0) "Orchestrator " else "") + s.name, fontWeight = FontWeight.SemiBold)
                    if (!a.helper) Text(s.place.ifEmpty { a.where }, color = c.muted, fontSize = 14.sp)
                    Text(state.first + if (s.helpersWorking > 0) ", ${s.helpersWorking} helper${if (s.helpersWorking == 1) "" else "s"} at work" else "", color = state.second, fontSize = 14.sp)
                }
                val grown = s.contextTokens - s.baseTokens
                Text(
                    (if (s.baseTokens > 0) "Context: began with ${tokens(s.baseTokens)}, now ${tokens(s.contextTokens)}" + (if (grown > 0) " (${tokens(grown)} picked up)" else "") else "Context: ${tokens(s.contextTokens)} now") +
                        (if (s.contextTokens >= LARGE_CONTEXT) ". Large" else "") + ". ${a.calls} model calls" + (if (a.startedAt > 0) ", started ${ago(now, a.startedAt)}" else ""),
                    fontSize = 14.sp,
                )
                Text("Used: ${s.costUsd?.let { usd(it) + if (s.costIncomplete) " or more" else "" } ?: "price unknown"} at list price, ${tokens(s.inputTokens)} in, ${tokens(s.outputTokens)} out" + if (!a.helper && s.openTasks > 1) ", across its ${s.openTasks} open tasks" else "", color = c.muted, fontSize = 14.sp)
                if (a.brief.isNotBlank()) Column {
                    Text(if (a.helper) "What it was told" else "How the session began", color = c.muted, fontSize = 13.sp)
                    SelectionContainer { Text(if (whole || a.brief.length <= 320) a.brief else a.brief.take(320) + "…", fontSize = 14.sp) }
                    if (a.brief.length > 320) TextButton({ whole = !whole }, contentPadding = PaddingValues(0.dp)) { Text(if (whole) "Show less" else "Show all of it") }
                }
                if (onTask != null && a.tasks.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Holds", Modifier.padding(top = 12.dp), color = c.muted, fontSize = 13.sp)
                    a.tasks.forEach { id -> TextButton({ onTask(id) }) { Text(id) } }
                }
                if (a.files.isNotEmpty()) Text("Changing now: " + a.files.take(6).joinToString(", ") { it.substringAfterLast('/') } + (if (a.files.size > 6) " and ${a.files.size - 6} more" else ""), fontSize = 14.sp)
                if (!a.helper) Text((if (s.mail.isNotEmpty()) "Mailbox ${s.mail}, session ${s.id.take(8)}" else "No mailbox yet, session ${s.id.take(8)}"), color = c.muted, fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilledTonalButton({ scope.launch { tail = client.fetch("/api/sessions/${s.id}/tail") ?: "Its record can't be read from here." } }) { Text(if (tail == null) "What is it doing?" else "Look again") }
                    if (tail != null) TextButton({ tail = null }) { Text("Hide") }
                    if (s.pane) TextButton({ scope.launch { tail = client.fetch("/api/sessions/${s.id}/screen") ?: "Its terminal can't be read: Claude Code may have closed there." } }) { Text("See its terminal") }
                    if (s.pane || a.helper) TextButton({ scope.launch { client.send(HttpMethod.Post, "/api/sessions/${s.id}/open", "{}") } }) { Text(if (a.helper) "Follow it in a Rex tab" else "Show in Rex") }
                    TextButton({ copyText(a.transcript) }) { Text("Copy path of its record") }
                }
                tail?.let { SelectionContainer { Text(it, Modifier.fillMaxWidth().background(c.page, RoundedCornerShape(6.dp)).padding(10.dp), fontSize = 13.sp) } }
                a.notes.forEach { n ->
                    Column(Modifier.fillMaxWidth().background(c.page, RoundedCornerShape(6.dp)).padding(10.dp)) {
                        Text("You, ${ago(now, n.at)}: ${n.text}", fontSize = 14.sp)
                        val late = n.deliveredAt == null && now - n.at > NOTE_LATE_MIN * 60_000L
                        if (n.typed) Text("Typed into its terminal", color = c.go, fontSize = 13.sp) else Text(
                            n.deliveredAt?.let { "It got this ${ago(now, it)}" } ?: if (late) "Not delivered for ${minutes((now - n.at) / 60_000.0)}: " + (if (s.state == SessionState.Working) "it is working, so its hook may be off" else "it is idle and only reads notes when it works")
                            else "Waiting: it gets this when it next finishes a step",
                            color = if (n.deliveredAt != null) c.go else if (late) c.bad else c.warn, fontSize = 13.sp,
                        )
                    }
                }
                // A helper never pauses to listen and a closed session is gone, so only a live main session can be written to.
                if (!a.helper && s.state != SessionState.Ended) {
                    OutlinedTextField(words, { words = it }, Modifier.fillMaxWidth(), placeholder = { Text("Write to this agent") }, minLines = 2)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button({
                            scope.launch {
                                if (client.send(HttpMethod.Post, "/api/sessions/${s.id}/notes", requestJson.encodeToString(serializer<NewNote>(), NewNote(words.trim(), task))) != null) { words = ""; sent++; onChanged() }
                            }
                        }, enabled = words.isNotBlank()) { Text(if (s.pane) "Leave a note" else "Send") }
                        // Typing into its terminal reaches it now, also when it is idle and would never look at the board.
                        if (s.pane) Button({
                            scope.launch {
                                if (client.send(HttpMethod.Post, "/api/sessions/${s.id}/type", requestJson.encodeToString(serializer<NewNote>(), NewNote(words.replace('\n', ' ').trim(), task))) != null) { words = ""; onChanged() }
                            }
                        }, enabled = words.isNotBlank()) { Text("Type it to the agent now") }
                        Text(if (s.pane) "Now: typed into its terminal as if you were there. A note waits until it finishes a step" else if (s.state == SessionState.Working) "It reads this when it finishes its current step" else "It is idle: it reads this when it next does something", color = c.muted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    content()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListedFile(client: BoardClient, t: Task, index: Int, f: TaskFile, onRead: (Doc) -> Unit) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf("") }
    val path = "/api/tasks/${t.id}/files/$index"
    val name = f.path.substringAfterLast('/')
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(name + (f.line?.let { ", line $it" } ?: ""), fontWeight = FontWeight.SemiBold)
            if (f.note.isNotBlank()) Text(f.note, fontSize = 15.sp)
            SelectionContainer { Text(f.path, color = c.muted, fontSize = 13.sp) }
            if (problem.isNotEmpty()) Text(problem, color = c.bad, fontSize = 14.sp)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FilledTonalButton({
                scope.launch {
                    client.send(HttpMethod.Get, path)?.let {
                        val v = boardJson.decodeFromString(serializer<FileView>(), it)
                        problem = v.problem
                        if (v.problem.isEmpty()) onRead(Doc(name, f.path, v.text, name.substringAfterLast('.', ""), f.line, v.diff, v.diffNote, v.more))
                    }
                }
            }) { Text("Open") }
            TextButton({ scope.launch { client.send(HttpMethod.Post, "$path/reveal", "{}") } }) { Text("Finder") }
            TextButton({ copyText(f.path) }) { Text("Copy path") }
        }
    }
}

@Composable
private fun Picture(client: BoardClient, t: Task, name: String) {
    var loaded by remember { mutableStateOf(false) }
    // Loaded again when the task changes, in case the agent replaced the picture.
    val picture by produceState<ImageBitmap?>(null, t.id, name, t.updatedAt) { client.image(t.id, name)?.let { value = it }; loaded = true }
    var big by remember { mutableStateOf(false) }
    Column {
        picture?.let { Image(it, name, Modifier.heightIn(max = if (big) 900.dp else 260.dp).clickable(onClickLabel = "Resize") { big = !big }) }
        Text(if (picture == null) (if (loaded) "$name couldn't be shown" else "Loading $name") else name, color = LocalColors.current.muted, fontSize = 13.sp)
    }
}

@Composable
private fun Fact(name: String, value: String) = Column {
    Text(name, color = LocalColors.current.muted, fontSize = 13.sp)
    Text(value, fontSize = 15.sp)
}
