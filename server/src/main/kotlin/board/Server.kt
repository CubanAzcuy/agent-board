package board

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.serializer
import java.io.File
import java.security.MessageDigest

fun main() {
    val host = System.getenv("HOST") ?: "127.0.0.1"
    val port = System.getenv("PORT")?.toInt() ?: 8790
    val token = System.getenv("BOARD_TOKEN")?.takeIf { it.isNotBlank() }
    val local = host in listOf("127.0.0.1", "localhost")
    require(token != null || local) { "Set BOARD_TOKEN before opening the board to other machines (HOST=$host)" }
    // Nothing slows down guessing the token, so its length has to.
    require(token == null || local || token.length >= 32) { "BOARD_TOKEN needs at least 32 characters when the board is open to other machines (HOST=$host)" }
    val store = Store(File(System.getenv("BOARD_DATA") ?: "data/board.json"))
    println("Agent board: http://$host:$port")
    embeddedServer(CIO, port = port, host = host) { board(store, ApiChecks(), token) }.start(wait = true)
}

fun Application.board(store: Store, checks: ApiChecks, token: String?) {
    install(ContentNegotiation) { json(boardJson) }
    // Not for the viewer's files: packing would break ranges.
    install(Compression) { gzip { condition { response.headers[HttpHeaders.AcceptRanges] == null } } }
    install(StatusPages) {
        exception<Problem> { call, e -> call.respond(HttpStatusCode.fromValue(e.code), ApiError(e.message!!)) }
        exception<BadRequestException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(e.message ?: "Bad request")) }
    }
    suspend fun apis() = withContext(Dispatchers.IO) { checks.all(store.read().apis) }
    suspend fun runView(id: String) = store.board(apis()).runs.find { it.run.id == id } ?: throw Problem(404, "No run '$id'")

    routing {
        // The check is part of the routes, so it sees a request the way routing does: however its address is spelled, it cannot go round.
        route("/api") {
            install(ApiGuard) { this.token = token }
            get {
                val guide = Store::class.java.getResource("/guide.txt")!!.readText()
                call.respondText(guide.replace("{{base}}", "http://${call.request.headers[HttpHeaders.Host]}"))
            }
            // A page that asks every second mostly hears "nothing new", which costs neither side anything.
            get("/board") {
                val board = store.boardSince(call.request.queryParameters["since"], apis())
                if (board == null) call.respond(HttpStatusCode.NoContent) else call.respond(board)
            }
            get("/leases") { call.respond(store.leases()) }
            post("/leases") { call.respond(HttpStatusCode.Created, store.lease(call.body())) }
            post("/leases/release") { call.respond(mapOf("released" to store.release(call.body()))) }
            post("/jobs") { call.respond(HttpStatusCode.Created, store.addJob(call.body())) }
            get("/agents") { call.respond(withContext(Dispatchers.IO) { store.allAgents() }) }
            get("/tasks/{id}/agents") { call.respond(store.agents(store.taskId(call.id()))) }
            post("/sessions/{id}/notes") { call.respond(HttpStatusCode.Created, store.addNote(call.id(), call.body())) }
            // These three reach into the terminal the sessions run in. They work only for a pane where Claude Code is still running.
            post("/sessions/{id}/type") { val n = call.body<NewNote>(); call.respond(HttpStatusCode.Created, withContext(Dispatchers.IO) { store.typeTo(call.id(), n) }) }
            get("/sessions/{id}/screen") { val se = store.session(call.id()); call.respondText(withContext(Dispatchers.IO) { Rex.screen(se) }) }
            post("/sessions/{id}/open") { withContext(Dispatchers.IO) { store.openInRex(call.id()) }; call.respond(HttpStatusCode.NoContent) }
            post("/sessions/{id}/notes/take") { call.respond(store.takeNotes(call.id())) }
            get("/sessions/{id}/tail") { call.respondText(withContext(Dispatchers.IO) { store.tail(call.id()) }) }
            get("/sessions/{id}/notices") { call.respond(store.notices(call.id(), call.request.queryParameters["after"]?.toIntOrNull() ?: 120)) }
            get("/sessions/{id}/quiet") { call.respond(store.quietTasks(call.id(), call.request.queryParameters["after"]?.toIntOrNull() ?: 120)) }
            put("/sessions/{id}") {
                if (!call.request.contentType().match(ContentType.Application.Json)) throw Problem(415, "Send Content-Type: application/json")
                call.respond(store.putSession(call.id(), call.body()))
            }
            post("/runs") { call.respond(HttpStatusCode.Created, store.addRun(call.body())) }
            post("/stop") { val stop = call.body<StopAll>(); call.respond(withContext(Dispatchers.IO) { store.stopAll(stop) }) }
            post("/resume") { call.respond(store.resumeAll()) }
            post("/example") { call.respond(HttpStatusCode.Created, store.addExample()) }
            get("/runs/{id}") { call.respond(runView(store.runId(call.id()))) }
            get("/runs/{id}/handoff") {
                val board = store.board(apis())
                val run = board.runs.find { it.run.id == store.runId(call.id()) } ?: throw Problem(404, "No run '${call.id()}'")
                call.respondText(handoff(run, board.runs.flatMap { r -> r.tasks.mapNotNull { it.session } }.distinctBy { it.id }, board.now), ContentType.parse("text/markdown; charset=utf-8"))
            }
            post("/runs/{id}/archive") {
                val id = store.runId(call.id())
                val board = store.board(apis())
                val run = board.runs.find { it.run.id == id } ?: throw Problem(404, "No run '$id'")
                call.respond(withContext(Dispatchers.IO) { store.archiveRun(id, handoff(run, run.tasks.mapNotNull { it.session }.distinctBy { it.id }, board.now)) })
            }
            post("/archive/{id}/restore") { call.respond(withContext(Dispatchers.IO) { store.restoreRun(call.id()) }) }
            post("/runs/{id}/stop") { call.respond(store.stopRun(store.runId(call.id()), call.body())) }
            post("/runs/{id}/resume") { call.respond(store.resumeRun(store.runId(call.id()))) }
            patch("/runs/{id}") { call.respond(store.patchRun(store.runId(call.id()), call.body())) }
            delete("/runs/{id}") { store.deleteRun(store.runId(call.id())); call.respond(HttpStatusCode.NoContent) }
            get("/runs/{id}/ready") { call.respond(runView(store.runId(call.id())).tasks.filter { it.ready.state == Ready.Ready }.sortedBy { it.order }.map { it.task }) }
            post("/runs/{id}/tasks") { call.respond(HttpStatusCode.Created, store.addTasks(store.runId(call.id()), call.body<NewTasks>().tasks)) }
            post("/tasks/{id}/claim") { call.respond(store.claim(store.taskId(call.id()), call.body(), apis())) }
            patch("/tasks/{id}") { call.respond(store.patch(store.taskId(call.id()), call.body(), apis())) }
            post("/tasks/{id}/usage") { call.respond(store.usage(store.taskId(call.id()), call.body())) }
            put("/tasks/{id}/images/{name}") {
                if ((call.request.contentLength() ?: Long.MAX_VALUE) > 10_000_000) throw Problem(400, "Images must be under 10 MB")
                val bytes = call.receive<ByteArray>()
                call.respond(withContext(Dispatchers.IO) { store.addImage(store.taskId(call.id()), call.parameters["name"]!!, bytes) })
            }
            get("/tasks/{id}/images/{name}") {
                call.response.header("X-Content-Type-Options", "nosniff")
                call.respondFile(store.image(store.taskId(call.id()), call.parameters["name"]!!))
            }
            // Reading files is only for a board on your own computer. One with a token may be on the internet.
            get("/tasks/{id}/files/{index}") {
                if (token != null) throw Problem(403, "Files can only be read when the board runs on your own computer")
                call.respond(withContext(Dispatchers.IO) { store.viewFile(store.taskId(call.id()), call.parameters["index"]!!.toIntOrNull()) })
            }
            // The viewer: a listed file of a task, or a document of a run. Like files, only on a board on your own computer.
            fun listed(call: ApplicationCall): Pair<File, Int?> {
                if (token != null) throw Problem(403, "Files can only be read when the board runs on your own computer")
                val id = call.parameters["id"]!!
                val n = call.parameters["n"]!!.toIntOrNull()
                return when (call.parameters["scope"]) {
                    "task" -> store.listedFile(store.taskId(id), n).let { it.second to it.first.line }
                    "run" -> store.listedDoc(store.runId(id), n).second to null
                    else -> throw Problem(404, "Not found")
                }
            }
            get("/view/{scope}/{id}/{n}") {
                val (f, line) = listed(call)
                call.respond(withContext(Dispatchers.IO) { store.docView(f, line) })
            }
            get("/view/{scope}/{id}/{n}/{path...}") {
                val (f, _) = listed(call)
                val doc = withContext(Dispatchers.IO) { docFile(f, call.parameters.getAll("path").orEmpty(), call.request.header(HttpHeaders.Range)) }
                doc.headers.forEach { (name, value) -> call.response.header(name, value) }
                val status = HttpStatusCode.fromValue(doc.code)
                val source = doc.file
                if (source == null) call.respond(status, ByteArray(0))
                else call.respondOutputStream(ContentType.parse(doc.type), status, doc.length) {
                    withContext(Dispatchers.IO) {
                        source.inputStream().use { input ->
                            input.skipNBytes(doc.from)
                            val piece = ByteArray(262_144)
                            var left = doc.length
                            while (left > 0) {
                                val got = input.read(piece, 0, minOf(left, piece.size.toLong()).toInt())
                                if (got <= 0) break
                                write(piece, 0, got)
                                left -= got
                            }
                        }
                    }
                }
            }
            // Shows the file in Finder. It never opens it, because opening some files would run them.
            post("/tasks/{id}/files/{index}/reveal") {
                if (token != null) throw Problem(403, "Finder only works when the board runs on your own computer")
                val (_, f) = store.listedFile(store.taskId(call.id()), call.parameters["index"]!!.toIntOrNull())
                if (!f.exists()) throw Problem(404, "This file doesn't exist")
                withContext(Dispatchers.IO) { ProcessBuilder("/usr/bin/open", "-R", f.absolutePath).start() }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/apis") { val a = call.body<ApiDef>(); store.putApi(a); call.respond(withContext(Dispatchers.IO) { checks.check(a) }) }
            delete("/apis/{id}") { store.deleteApi(call.id()); call.respond(HttpStatusCode.NoContent) }
        }
        staticResources("/", "web")
    }
}

class GuardConfig { var token: String? = null }

/** Who may use the API: with a token, whoever sends it; without one, only this machine, asked for by its own name. */
val ApiGuard = createRouteScopedPlugin("ApiGuard", ::GuardConfig) {
    val token = pluginConfig.token
    onCall { call ->
        if (token != null) {
            val sent = call.request.header(HttpHeaders.Authorization).orEmpty().removePrefix("Bearer ")
            if (!MessageDigest.isEqual(sent.toByteArray(), token.toByteArray())) throw Problem(401, "Missing or wrong token")
        } else if (call.request.host() !in listOf("127.0.0.1", "localhost")) {
            // Checking the name stops other websites from reaching in.
            throw Problem(403, "Use http://127.0.0.1")
        }
        if (call.request.httpMethod in listOf(HttpMethod.Post, HttpMethod.Patch) && !call.request.contentType().match(ContentType.Application.Json))
            throw Problem(415, "Send Content-Type: application/json")
    }
}

private fun ApplicationCall.id() = parameters["id"]!!

private suspend inline fun <reified T> ApplicationCall.body(): T = try {
    requestJson.decodeFromString(serializer<T>(), receiveText())
} catch (e: SerializationException) {
    throw Problem(400, e.message?.lineSequence()?.first() ?: "Bad JSON")
}
