package board

import androidx.compose.runtime.*
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import androidx.compose.ui.graphics.ImageBitmap
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.serializer

/** Holds what the screen shows. The server does all the maths, this only fetches and sends. */
@Stable
class BoardClient {
    private val http = HttpClient { install(HttpTimeout) { requestTimeoutMillis = 8_000 } }
    var board by mutableStateOf<Board?>(null); private set
    var offline by mutableStateOf<String?>(null); private set
    var error by mutableStateOf<String?>(null)

    suspend fun poll() {
        while (true) {
            refresh()
            delay(1_000)
        }
    }

    private suspend fun refresh() {
        try {
            // An empty answer means nothing changed since the board we already show.
            val text = call(HttpMethod.Get, "/api/board" + (board?.version?.takeIf { it.isNotEmpty() }?.let { "?since=$it" } ?: ""))
            if (text.isNotEmpty()) board = boardJson.decodeFromString(serializer<Board>(), text)
            offline = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            offline = (e as? Refused)?.message ?: "Can't reach the board at $boardUrl"
        }
    }

    /** Sends a change, then refreshes. Returns the response, or null after showing the error. */
    suspend fun send(method: HttpMethod, path: String, json: String? = null): String? = try {
        call(method, path, json).also { error = null; refresh() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        error = (e as? Refused)?.message ?: "Can't reach the board at $boardUrl"
        null
    }

    /** Reads something for one view. Null when it can't be had, without putting an error on the whole board. */
    suspend fun fetch(path: String): String? = try {
        call(HttpMethod.Get, path)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }

    suspend fun image(taskId: String, name: String): ImageBitmap? = try {
        val res = http.get("$boardUrl/api/tasks/$taskId/images/$name") { if (boardToken.isNotEmpty()) header(HttpHeaders.Authorization, "Bearer $boardToken") }
        if (res.status.isSuccess()) decodeImage(res.bodyAsBytes()) else null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }

    private suspend fun call(method: HttpMethod, path: String, json: String? = null): String {
        val res = http.request(boardUrl + path) {
            this.method = method
            if (boardToken.isNotEmpty()) header(HttpHeaders.Authorization, "Bearer $boardToken")
            if (json != null) { contentType(ContentType.Application.Json); setBody(json) }
        }
        val text = res.bodyAsText()
        if (!res.status.isSuccess()) {
            throw Refused(runCatching { boardJson.decodeFromString(serializer<ApiError>(), text).error }.getOrDefault("The board answered with error ${res.status.value}"))
        }
        return text
    }

    private class Refused(message: String) : Exception(message)
}
