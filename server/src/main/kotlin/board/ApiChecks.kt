package board

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Works out which APIs can be used right now. URL results are kept for a few seconds. */
class ApiChecks(private val ttlMs: Long = 10_000) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val cache = ConcurrentHashMap<ApiDef, Pair<Long, ApiStatus>>()

    fun all(defs: List<ApiDef>) = defs.map(::check)

    fun check(d: ApiDef): ApiStatus {
        val now = System.currentTimeMillis()
        cache[d]?.let { (at, status) -> if (now - at < ttlMs) return status }
        return run(d).also { cache[d] = System.currentTimeMillis() to it }
    }

    private fun run(d: ApiDef): ApiStatus = when (d.kind) {
        ApiKind.Command -> {
            val found = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, d.target).let { f -> f.isFile && f.canExecute() } }
            ApiStatus(d, found, if (found) "installed" else "'${d.target}' is not installed")
        }
        ApiKind.Env -> {
            val set = !System.getenv(d.target).isNullOrBlank()
            ApiStatus(d, set, if (set) "${d.target} is set" else "${d.target} is not set")
        }
        ApiKind.Manual -> ApiStatus(d, d.available, if (d.available) "marked available" else "marked unavailable")
        ApiKind.Url -> try {
            val res = http.send(HttpRequest.newBuilder(URI(d.target)).timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString())
            when {
                res.statusCode() !in 200..299 -> ApiStatus(d, false, "answered with error ${res.statusCode()}")
                d.contains.isNotEmpty() && d.contains !in res.body() -> ApiStatus(d, false, "running, but '${d.contains}' was not found")
                else -> ApiStatus(d, true, "answering")
            }
        } catch (e: Exception) {
            ApiStatus(d, false, "not answering")
        }
    }
}
