package board

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ServerTest {
    private val file = createTempDirectory("board").resolve("board.json").toFile()

    private fun board(token: String? = null, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val store = Store(file)
        store.putApi(ApiDef("yes", "Yes", ApiKind.Manual, available = true))
        application { board(store, ApiChecks(0), token) }
        block()
    }

    private suspend fun ApplicationTestBuilder.send(method: String, path: String, json: String) = client.request(path) {
        this.method = HttpMethod(method); contentType(ContentType.Application.Json); setBody(json)
    }

    @Test fun fullRun() = board {
        assertEquals(201, send("POST", "/api/runs", """{"name":"n"}""").status.value)
        val tasks = """{"tasks":[{"key":"a","title":"A","needs":["yes"]},{"key":"b","title":"B","needs":["yes"],"deps":["a"]},{"key":"c","title":"C","needs":["nope"]}]}"""
        assertEquals(201, send("POST", "/api/runs/r1/tasks", tasks).status.value)
        assertEquals(409, send("POST", "/api/tasks/r1-b/claim", "{}").status.value)
        assertEquals(409, send("POST", "/api/tasks/r1-c/claim", "{}").status.value)
        assertEquals(200, send("POST", "/api/tasks/r1-a/claim", """{"agent":"one"}""").status.value)
        assertEquals(409, send("POST", "/api/tasks/r1-a/claim", """{"agent":"two"}""").status.value)
        send("POST", "/api/tasks/r1-a/usage", """{"model":"claude-opus-5-6","inputTokens":1000000}""")
        send("PATCH", "/api/tasks/r1-a", """{"status":"done","log":"You: checked it"}""")
        assertTrue("\"r1-b\"" in client.get("/api/runs/r1/ready").bodyAsText())
        val doc = client.get("/api/runs/N/handoff").bodyAsText()
        assertTrue("# Handoff: n (N)" in doc && "**N-a** A" in doc && "nothing attached" in doc && "Reported on tasks: \$4.00" in doc, doc)
        val saved = Store(file).read().tasks.first()
        assertEquals(4.0, saved.costUsd); assertEquals("one", saved.agent); assertEquals(100, saved.progress)
    }

    @Test fun reviewNeedsAQuestionAndImagesAreServed() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]}]}""")
        assertEquals(400, send("PATCH", "/api/tasks/r1-a", """{"status":"review"}""").status.value)
        assertEquals(400, send("PATCH", "/api/tasks/r1-a", """{"links":[{"label":"x","url":"javascript:alert(1)"}]}""").status.value)
        assertEquals(200, send("PATCH", "/api/tasks/r1-a", """{"status":"review","ask":"A or B?","result":"text"}""").status.value)
        assertEquals(200, client.put("/api/tasks/r1-a/images/s.png") { setBody(byteArrayOf(1, 2, 3)) }.status.value)
        assertEquals(400, client.put("/api/tasks/r1-a/images/s.html") { setBody(byteArrayOf(1)) }.status.value)
        assertContentEquals(byteArrayOf(1, 2, 3), client.get("/api/tasks/r1-a/images/s.png").readRawBytes())
        assertEquals(404, client.get("/api/tasks/r1-a/images/..%2F..%2Fboard.json").status.value)
        send("PATCH", "/api/tasks/r1-a", """{"status":"running","log":"You: A"}""")
        assertEquals("", Store(file).read().tasks.first().ask)
    }

    @Test fun onlyListedFilesCanBeRead() = board {
        val f = file.resolveSibling("note.txt").apply { writeText("one\ntwo") }
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]}]}""")
        assertEquals(400, send("PATCH", "/api/tasks/r1-a", """{"files":[{"path":"note.txt"}]}""").status.value)
        assertEquals(200, send("PATCH", "/api/tasks/r1-a", """{"status":"review","ask":"ok?","options":["Yes"],"files":[{"path":"${f.path}"},{"path":"/nope"}]}""").status.value)
        assertTrue("one\\ntwo" in client.get("/api/tasks/r1-a/files/0").bodyAsText())
        assertTrue("doesn't exist" in client.get("/api/tasks/r1-a/files/1").bodyAsText())
        assertEquals(404, client.get("/api/tasks/r1-a/files/2").status.value)
        // Keys and sign-in records are never shown, by name, by folder, or through a link to one.
        val key = java.io.File(f.parentFile, "id_ed25519").also { it.writeText("PRIVATE") }
        val link = java.io.File(f.parentFile, "notes.txt").also { java.nio.file.Files.createSymbolicLink(it.toPath(), key.toPath()) }
        val secrets = listOf(key.path, link.path, "~/.ssh/config", java.io.File(f.parentFile, ".env.local").also { it.writeText("A=1") }.path)
        send("PATCH", "/api/tasks/r1-a", """{"files":[${secrets.joinToString(",") { """{"path":"$it"}""" }}]}""")
        for (i in secrets.indices) {
            val shown = client.get("/api/tasks/r1-a/files/$i").bodyAsText()
            assertTrue("doesn't show keys" in shown && "PRIVATE" !in shown, "${secrets[i]} was shown: $shown")
        }
    }

    @Test fun showsWhatChangedSinceTheLastCommit() = board {
        val repo = createTempDirectory("repo").toFile()
        fun git(vararg a: String) = assertEquals(0, ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", *a).directory(repo).redirectErrorStream(true).start().also { it.inputStream.readAllBytes() }.waitFor())
        val f = repo.resolve("A.kt").apply { writeText("val a = 1\n") }
        val same = repo.resolve("B.kt").apply { writeText("val b = 1\n") }
        git("init"); git("add", "."); git("commit", "-m", "x")
        f.writeText("val a = 2\n")
        val new = repo.resolve("C.kt").apply { writeText("val c = 1\n") }
        val outside = file.resolveSibling("note.txt").apply { writeText("x") }
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]}]}""")
        val files = listOf(f, same, new, outside).joinToString(",") { """{"path":"${it.path}"}""" }
        assertEquals(200, send("PATCH", "/api/tasks/r1-a", """{"files":[$files]}""").status.value)
        suspend fun view(i: Int) = boardJson.decodeFromString(FileView.serializer(), client.get("/api/tasks/r1-a/files/$i").bodyAsText())
        assertTrue("-val a = 1\n+val a = 2" in view(0).diff!!)
        assertEquals("No changes since the last commit.", view(1).diffNote)
        assertTrue("new file" in view(2).diffNote)
        assertTrue("isn't in a Git repository" in view(3).diffNote)
    }

    @Test fun nothingNewIsAnEmptyAnswer() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        val version = boardJson.decodeFromString(Board.serializer(), client.get("/api/board").bodyAsText()).version
        assertEquals(204, client.get("/api/board?since=$version").status.value)
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]}]}""")
        assertEquals(200, client.get("/api/board?since=$version").status.value)
        assertEquals(200, client.get("/api/board?since=nonsense").status.value)
    }

    @Test fun aSessionShowsOnItsTaskAndIsNeverCountedTwice() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]},{"key":"b","title":"B","needs":["yes"]}]}""")
        // A million tokens into the one-hour cache of a model that costs 4 a million to read: 8.
        val report = """{"id":"x","uses":[{"model":"claude-opus-5-6[1m]","cacheWrite1hTokens":1000000}],"contextTokens":5000,"tasks":{"r1-a":2,"r1-b":1},"activeAt":${System.currentTimeMillis() - 20 * 60_000}}"""
        repeat(2) { assertEquals(200, send("PUT", "/api/sessions/s1", report).status.value) }
        send("PUT", "/api/sessions/s2", """{"id":"x","tasks":{"r1-b":5},"ended":true}""")
        val tasks = boardJson.decodeFromString(Board.serializer(), client.get("/api/board").bodyAsText()).runs[0].tasks.associate { it.task.key to it.session!! }
        assertEquals(8.0, tasks.getValue("a").costUsd); assertEquals(5000, tasks.getValue("a").contextTokens)
        assertEquals(SessionState.Idle, tasks.getValue("a").state); assertEquals(2, tasks.getValue("a").openTasks)
        assertEquals("s2", tasks.getValue("b").id); assertEquals(SessionState.Ended, tasks.getValue("b").state)
        assertEquals(400, send("PUT", "/api/sessions/s3", """{"id":"x","contextTokens":-1}""").status.value)
        send("POST", "/api/tasks/r1-a/claim", "{}")
        send("POST", "/api/tasks/r1-a/usage", """{"model":"claude-opus-5-6","cacheWriteTokens":1000000,"cacheWrite1hTokens":1000000}""")
        assertEquals(13.0, Store(file).read().tasks.first().costUsd)
    }

    @Test fun aStoppedRunStartsNothingAndTellsItsSessions() = board {
        send("POST", "/api/runs", """{"name":"n","notDoing":"No Windows build"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]},{"key":"b","title":"B","needs":["yes"]}]}""")
        send("POST", "/api/tasks/r1-a/claim", "{}")
        send("PUT", "/api/sessions/s1", """{"id":"x","tasks":{"r1-a":5}}""")
        assertEquals(400, send("POST", "/api/runs/r1/stop", """{"reason":" "}""").status.value)
        assertEquals(200, send("POST", "/api/runs/N/stop", """{"reason":"The base tests can't be trusted","by":"tester"}""").status.value)
        assertEquals(409, send("POST", "/api/runs/r1/stop", """{"reason":"again"}""").status.value)
        assertEquals(409, send("POST", "/api/tasks/r1-b/claim", "{}").status.value)
        assertEquals("[]", client.get("/api/runs/r1/ready").bodyAsText())
        assertTrue("can't be trusted" in client.get("/api/sessions/s1/notices").bodyAsText())
        assertTrue("\"stopped\":[]" in client.get("/api/sessions/other/notices").bodyAsText())
        // What is running is not killed: it can still report and finish.
        assertEquals(200, send("PATCH", "/api/tasks/r1-a", """{"status":"done","result":"made"}""").status.value)
        val doc = client.get("/api/runs/r1/handoff").bodyAsText()
        assertTrue("**Stopped**" in doc && "No Windows build" in doc, doc)
        assertEquals(200, send("POST", "/api/runs/r1/resume", "{}").status.value)
        assertEquals(200, send("POST", "/api/tasks/r1-b/claim", "{}").status.value)
    }

    @Test fun doneNeedsTheWorkUnlessAPersonSaysSo() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]},{"key":"b","title":"B","needs":["yes"]},{"key":"c","title":"C","needs":["yes"]}]}""")
        listOf("a", "b", "c").forEach { send("POST", "/api/tasks/r1-$it/claim", "{}") }
        assertEquals(400, send("PATCH", "/api/tasks/r1-a", """{"status":"done","log":"finished"}""").status.value)
        assertEquals(200, send("PATCH", "/api/tasks/r1-a", """{"status":"done","files":[{"path":"/tmp/x"}]}""").status.value)
        assertEquals(200, send("PATCH", "/api/tasks/r1-b", """{"status":"done","log":"You: fine by me"}""").status.value)
        send("PATCH", "/api/tasks/r1-c", """{"status":"review","ask":"ok?"}""")
        assertEquals(200, send("PATCH", "/api/tasks/r1-c", """{"status":"done"}""").status.value)
    }

    @Test fun aRunNobodyWorksOnIsStalled() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]},{"key":"b","title":"B","needs":["yes"]}]}""")
        suspend fun stalled() = boardJson.decodeFromString(Board.serializer(), client.get("/api/board").bodyAsText()).runs[0].summary.stalled
        assertFalse(stalled()) // not begun yet
        send("POST", "/api/tasks/r1-a/claim", "{}")
        assertFalse(stalled()) // somebody just reported
        send("PATCH", "/api/tasks/r1-a", """{"status":"done","result":"x"}""")
        assertTrue(stalled()) // b could start and nobody is there
        send("PUT", "/api/sessions/s1", """{"id":"x","tasks":{"r1-b":5}}""")
        assertFalse(stalled()) // a session that has it is at work
        send("PATCH", "/api/tasks/r1-b", """{"status":"review","ask":"ok?"}""")
        send("PUT", "/api/sessions/s1", """{"id":"x","tasks":{"r1-b":5},"ended":true}""")
        assertFalse(stalled()) // only waiting for the person
    }

    @Test fun whoDidTheWorkCantReviewIt() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        assertEquals(400, send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"x","title":"X","needs":["yes"],"reviews":"nothing"}]}""").status.value)
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"work","title":"W","needs":["yes"]},{"key":"check","title":"C","needs":["yes"],"deps":["work"],"reviews":"work"}]}""")
        send("POST", "/api/tasks/r1-work/claim", """{"agent":"builder"}""")
        send("PATCH", "/api/tasks/r1-work", """{"status":"done","result":"made"}""")
        assertEquals(409, send("POST", "/api/tasks/r1-check/claim", """{"agent":"Builder"}""").status.value)
        assertEquals(400, send("POST", "/api/tasks/r1-check/claim", "{}").status.value)
        assertEquals(409, send("PATCH", "/api/tasks/r1-check", """{"status":"running","agent":"builder"}""").status.value)
        assertEquals(200, send("POST", "/api/tasks/r1-check/claim", """{"agent":"fresh"}""").status.value)
        // Another name does not make another pair of eyes: the sessions' own records show who it was.
        send("PUT", "/api/sessions/s1", """{"id":"x","tasks":{"r1-work":1,"r1-check":2}}""")
        val tasks = boardJson.decodeFromString(Board.serializer(), client.get("/api/board").bodyAsText()).runs[0].tasks.associate { it.task.key to it.ownReview }
        assertEquals(mapOf("work" to false, "check" to true), tasks)
    }

    @Test fun aFinishedRunCanBePutAwayAndBroughtBack() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]}]}""")
        assertEquals(409, send("POST", "/api/runs/r1/archive", "{}").status.value)
        send("POST", "/api/tasks/r1-a/claim", "{}")
        send("PATCH", "/api/tasks/r1-a", """{"status":"done","result":"made"}""")
        val before = Store(file).read()
        assertEquals(200, send("POST", "/api/runs/N/archive", "{}").status.value)
        val board = boardJson.decodeFromString(Board.serializer(), client.get("/api/board").bodyAsText())
        assertTrue(board.runs.isEmpty()); assertEquals("N", board.archived.single().code)
        assertTrue("# Handoff: n (N)" in file.resolveSibling("archive/r1-N-handoff.md").readText())
        assertEquals(404, client.get("/api/runs/r1").status.value)
        // A new run never takes the number of one that was put away.
        send("POST", "/api/runs", """{"name":"other"}""")
        assertEquals("r2", Store(file).read().runs.single().id)
        assertEquals(200, send("POST", "/api/archive/n/restore", "{}").status.value)
        assertEquals(404, send("POST", "/api/archive/n/restore", "{}").status.value)
        val after = Store(file).read()
        assertEquals(before.tasks, after.tasks); assertEquals(before.runs.single(), after.runs.first { it.id == "r1" }); assertTrue(after.archived.isEmpty())
    }

    @Test fun aTaskShowsItsAgentsAndWhatTheyCarry() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]},{"key":"b","title":"B","needs":["yes"]}]}""")
        send("PUT", "/api/sessions/main", """{"id":"x","tasks":{"r1-a":5},"baseTokens":20000,"contextTokens":150000,"brief":"build the thing","calls":40}""")
        send("PUT", "/api/sessions/main.helper1", """{"id":"x","parent":"main","named":["N-a","r1-zzz"],"baseTokens":9000,"contextTokens":30000,"brief":"You do N-a: check the build","ended":true}""")
        send("PUT", "/api/sessions/other.helper2", """{"id":"x","parent":"other","named":["r1-b"],"brief":"something else"}""")
        val agents = boardJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(AgentView.serializer()), client.get("/api/tasks/N-a/agents").bodyAsText())
        assertEquals(listOf("main", "main.helper1"), agents.map { it.session.id }); assertEquals(listOf(false, true), agents.map { it.helper })
        assertEquals(9000, agents[1].session.baseTokens); assertEquals(30000, agents[1].session.contextTokens); assertTrue("check the build" in agents[1].brief)
        assertEquals(404, client.get("/api/tasks/r1-nope/agents").status.value)
        // A record is only read from Claude Code's own folder, whatever a report says.
        send("PUT", "/api/sessions/liar", """{"id":"x","transcript":"${file.path}"}""")
        assertEquals(404, client.get("/api/sessions/liar/tail").status.value)
        assertEquals(404, client.get("/api/sessions/nobody/tail").status.value)
    }

    @Test fun whatThePersonWritesReachesTheSessionOnce() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]}]}""")
        send("PUT", "/api/sessions/main", """{"id":"x","tasks":{"r1-a":5}}""")
        send("PUT", "/api/sessions/main.h", """{"id":"x","parent":"main","named":["r1-a"]}""")
        assertEquals(404, send("POST", "/api/sessions/nobody/notes", """{"text":"hi"}""").status.value)
        assertEquals(409, send("POST", "/api/sessions/main.h/notes", """{"text":"hi"}""").status.value)
        assertEquals(400, send("POST", "/api/sessions/main/notes", """{"text":"  "}""").status.value)
        assertEquals(201, send("POST", "/api/sessions/main/notes", """{"text":"Use the old layout","task":"r1-a"}""").status.value)
        assertTrue("Use the old layout" in client.get("/api/tasks/r1-a/agents").bodyAsText())
        assertEquals("[]", send("POST", "/api/sessions/other/notes/take", "{}").bodyAsText())
        assertTrue("Use the old layout" in send("POST", "/api/sessions/main/notes/take", "{}").bodyAsText())
        assertEquals("[]", send("POST", "/api/sessions/main/notes/take", "{}").bodyAsText())
        assertTrue("deliveredAt" in client.get("/api/tasks/r1-a/agents").bodyAsText())
        // A report from the session does not wipe what was written to it.
        send("PUT", "/api/sessions/main", """{"id":"x","tasks":{"r1-a":6}}""")
        assertTrue("Use the old layout" in client.get("/api/tasks/r1-a/agents").bodyAsText())
    }

    @Test fun aHelperThatStopsIsMendedOrFlagged() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]}]}""")
        send("POST", "/api/tasks/r1-a/claim", "{}")
        send("PUT", "/api/sessions/main", """{"id":"x"}""")
        send("PUT", "/api/sessions/main.h", """{"id":"x","parent":"main","named":["r1-a"]}""")
        assertEquals("[]", send("POST", "/api/sessions/main/notes/take", "{}").bodyAsText())
        // The helper stops and the task is still running: the session that started it is told, once.
        repeat(2) { send("PUT", "/api/sessions/main.h", """{"id":"x","parent":"main","named":["r1-a"],"ended":true}""") }
        val told = send("POST", "/api/sessions/main/notes/take", "{}").bodyAsText()
        assertTrue("your helper h has stopped" in told && "r1-a" in told, told)
        assertEquals(1, Regex("has stopped").findAll(told).count())
    }

    @Test fun nothingIsTypedWhereClaudeIsNotRunning() = board {
        send("PUT", "/api/sessions/main", """{"id":"x","rex":"block:01a2b8d2-4e42-74ce-a938-8174552e4d68","pid":1}""")
        send("PUT", "/api/sessions/main.h", """{"id":"x","parent":"main"}""")
        assertEquals(400, send("PUT", "/api/sessions/bad", """{"id":"x","rex":"; rm -rf"}""").status.value)
        // pid 1 is not Claude Code, so the pane is never touched.
        assertEquals(409, send("POST", "/api/sessions/main/type", """{"text":"hello"}""").status.value)
        assertEquals(409, client.get("/api/sessions/main/screen").status.value)
        assertEquals(409, send("POST", "/api/sessions/main/open", "{}").status.value)
        assertEquals(409, send("POST", "/api/sessions/main.h/type", """{"text":"hello"}""").status.value)
        assertEquals(404, send("POST", "/api/sessions/nobody/type", """{"text":"hello"}""").status.value)
        assertFalse(Rex.claudeIn(ProcessHandle.current().pid()))
    }

    @Test fun everyLiveSessionIsListedWithItsContext() = board {
        val now = System.currentTimeMillis()
        send("PUT", "/api/sessions/alone", """{"id":"x","contextTokens":90000,"baseTokens":30000,"activeAt":$now,"cwd":"/Users/me/git/Movies","brief":"Fix the list"}""")
        send("PUT", "/api/sessions/alone.agent-h1", """{"id":"x","parent":"alone","contextTokens":20000,"activeAt":$now}""")
        send("PUT", "/api/sessions/closed", """{"id":"x","activeAt":$now,"ended":true}""")
        val list = boardJson.decodeFromString<List<AgentView>>(client.get("/api/agents").bodyAsText())
        // A session with no task at all is there, with what it began with and carries now, followed by its helper. A closed one is not.
        assertEquals(listOf("alone", "alone.agent-h1"), list.map { it.session.id })
        assertEquals(Triple(30000L, 90000L, "Movies"), Triple(list[0].session.baseTokens, list[0].session.contextTokens, list[0].where))
        assertTrue(list[1].helper)
        // A session whose process is gone is closed without having said so, and a note nobody will read goes with it.
        send("PUT", "/api/sessions/killed", """{"id":"x","activeAt":$now,"rex":"block:01a2b8d2-4e42-74ce-a938-8174552e4d68","pid":1}""")
        send("POST", "/api/sessions/killed/notes", """{"text":"are you there"}""")
        assertFalse("killed" in boardJson.decodeFromString<List<AgentView>>(client.get("/api/agents").bodyAsText()).map { it.session.id })
        assertEquals(409, send("POST", "/api/sessions/killed/notes", """{"text":"again"}""").status.value)
    }

    @Test fun aFileIsGivenToOneSessionAtATime() = board {
        fun body(holder: String, vararg paths: String, minutes: Int = 10) = """{"holder":"$holder","paths":[${paths.joinToString(",") { "\"$it\"" }}],"minutes":$minutes}"""
        assertEquals(201, send("POST", "/api/leases", body("one", "/w/a.kt", "/w/b.kt")).status.value)
        assertEquals(201, send("POST", "/api/leases", body("one", "/w/a.kt")).status.value, "its own file again: renewed")
        val refused = send("POST", "/api/leases", body("two", "/w/c.kt", "/w/b.kt"))
        assertEquals(409, refused.status.value)
        assertTrue("/w/b.kt" in refused.bodyAsText())
        // All or nothing: the file that was free was not taken either.
        assertEquals(201, send("POST", "/api/leases", body("three", "/w/c.kt")).status.value)
        // A folder and what lies in it get in each other's way, both ways round.
        assertEquals(409, send("POST", "/api/leases", body("two", "/w/")).status.value)
        assertEquals(201, send("POST", "/api/leases", body("two", "/x/")).status.value)
        assertEquals(409, send("POST", "/api/leases", body("one", "/x/deep/file.kt")).status.value)
        assertEquals(201, send("POST", "/api/leases", body("one", "/xy.kt")).status.value, "a name that only begins the same is another file")
        for (bad in listOf("relative.kt", "/", "/a/../b")) assertEquals(400, send("POST", "/api/leases", body("one", bad)).status.value, bad)
        assertEquals(400, send("POST", "/api/leases", body("one", "/w/z.kt", minutes = 0)).status.value)
        // Given back, it is free. A closed session holds nothing.
        send("POST", "/api/leases/release", """{"holder":"one","paths":["/w/b.kt"]}""")
        assertEquals(201, send("POST", "/api/leases", body("two", "/w/b.kt")).status.value)
        send("PUT", "/api/sessions/three", """{"id":"x","activeAt":${System.currentTimeMillis()},"ended":true}""")
        assertEquals(201, send("POST", "/api/leases", body("two", "/w/c.kt")).status.value)
        assertFalse("three" in client.get("/api/leases").bodyAsText())
    }

    @Test fun aSmallJobNeedsOnlyATitle() = board {
        assertEquals(400, send("POST", "/api/jobs", """{"title":" "}""").status.value)
        val first = boardJson.decodeFromString<Task>(send("POST", "/api/jobs", """{"title":"Fix the typo on the start page"}""").bodyAsText())
        val second = boardJson.decodeFromString<Task>(send("POST", "/api/jobs", """{"title":"Rename the folder","info":"docs to guide"}""").bodyAsText())
        assertEquals(first.runId, second.runId, "one run holds them all")
        assertEquals(listOf("j1", "j2", Status.Queued), listOf(first.key, second.key, second.status))
        assertEquals(200, send("POST", "/api/tasks/JOBS-j1/claim", """{"agent":"a"}""").status.value, "any agent may take one")
    }

    @Test fun runsHaveShortCodes() = board {
        assertTrue("\"code\":\"MC\"" in send("POST", "/api/runs", """{"name":"MetalCompose one"}""").bodyAsText())
        assertTrue("\"code\":\"MC2\"" in send("POST", "/api/runs", """{"name":"MetalCompose two"}""").bodyAsText())
        for (r in listOf("MC", "mc2")) assertEquals(201, send("POST", "/api/runs/$r/tasks", """{"tasks":[{"key":"t1","title":"A","needs":["yes"]}]}""").status.value)
        assertEquals(200, send("PATCH", "/api/tasks/MC2-T1", """{"progress":40}""").status.value)
        assertEquals(200, client.put("/api/tasks/MC2-T1/images/s.png") { setBody(byteArrayOf(1)) }.status.value)
        assertEquals(200, client.get("/api/tasks/r2-t1/images/s.png").status.value)
        assertEquals(listOf(0, 40), Store(file).read().tasks.map { it.progress })
        assertEquals(409, send("PATCH", "/api/runs/MC2", """{"code":"mc"}""").status.value)
        assertEquals(200, send("PATCH", "/api/runs/MC2", """{"code":"ui"}""").status.value)
        assertEquals(200, client.get("/api/runs/UI").status.value)
        // Boards saved before codes existed get them when they are opened.
        file.writeText(file.readText().replace(Regex(""","code":"[A-Z0-9]*""""), ""))
        assertEquals(listOf("MC", "MC2"), Store(file).read().runs.map { it.code })
    }

    @Test fun readyListFollowsPriority() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"]},{"key":"b","title":"B","needs":["yes"]},{"key":"c","title":"C","needs":["yes"],"priority":"high"}]}""")
        suspend fun ready() = Regex(""""id":"r1-(.)"""").findAll(client.get("/api/runs/r1/ready").bodyAsText()).joinToString("") { it.groupValues[1] }
        assertEquals("cab", ready())
        val before = Store(file).read().tasks[1].updatedAt
        assertEquals(200, send("PATCH", "/api/tasks/r1-b", """{"priority":"high"}""").status.value)
        assertEquals("bca", ready())
        assertEquals(before, Store(file).read().tasks[1].updatedAt)
        assertEquals(400, send("PATCH", "/api/tasks/r1-b", """{"priority":"urgent"}""").status.value)
        // Boards saved before priorities existed still open.
        file.writeText(file.readText().replace(Regex(""","priority":"[a-z]*""""), ""))
        assertEquals(setOf(Priority.Normal), Store(file).read().tasks.map { it.priority }.toSet())
    }

    @Test fun rejectsBadInput() = board {
        send("POST", "/api/runs", """{"name":"n"}""")
        assertEquals(400, send("POST", "/api/runs", """{"nme":"n"}""").status.value)
        assertEquals(400, send("POST", "/api/runs/r1/tasks", """{"tasks":[{"key":"a","title":"A","needs":["yes"],"deps":["a"]}]}""").status.value)
        assertEquals(404, send("PATCH", "/api/tasks/zzz", "{}").status.value)
        assertEquals(415, client.post("/api/runs") { setBody("""{"name":"n"}""") }.status.value)
        assertEquals(403, client.get("/api/board") { header("Host", "evil.example") }.status.value)
        // However the address is spelled, a route that answers has been through the check.
        for (path in listOf("/%61pi/board", "http://localhost//api/board", "/api//board", "/API/board", "/api/board/")) {
            val status = client.get(path) { header("Host", "evil.example") }.status.value
            assertTrue(status == 403 || status == 404, "$path answered $status to another website")
        }
        for (path in listOf("/%61pi/runs", "http://localhost//api/runs")) {
            val status = client.post(path) { header("Host", "evil.example"); contentType(ContentType.Application.Json); setBody("""{"name":"sneak"}""") }.status.value
            assertTrue(status == 403 || status == 404, "$path answered $status to another website")
            assertNotEquals(201, client.post(path) { setBody("""{"name":"sneak"}""") }.status.value, "$path took a body that was not sent as JSON")
        }
        assertTrue(Store(file).read().runs.none { it.name == "sneak" })
    }

    @Test fun tokenIsRequiredWhenSet() = board("secret") {
        assertEquals(401, client.get("/api/board").status.value)
        for (path in listOf("/%61pi/board", "http://localhost//api/board")) {
            val status = client.get(path).status.value
            assertTrue(status == 401 || status == 404, "$path answered $status without the token")
        }
        assertEquals(200, client.get("/api/board") { header("Authorization", "Bearer secret") }.status.value)
    }
}
