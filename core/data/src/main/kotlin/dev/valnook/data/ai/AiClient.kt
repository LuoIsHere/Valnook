package dev.valnook.data.ai

import dev.valnook.domain.ai.AiCleartext
import dev.valnook.domain.ai.AiConnection
import dev.valnook.domain.ai.AiException
import dev.valnook.domain.ai.AiProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI

data class AiHttpRequest(val method: String, val url: String, val headers: Map<String, String>, val body: ByteArray?,
    val timeoutMs: Int) {
    override fun toString() = "AiHttpRequest(method=$method)"
}

data class AiHttpResponse(val status: Int, val body: String) {
    override fun toString() = "AiHttpResponse(status=$status)"
}

/** Replaced in tests. Throws [IOException] for network trouble and [SocketTimeoutException] for a timeout. */
fun interface AiTransport {
    suspend fun execute(request: AiHttpRequest): AiHttpResponse
}

/**
 * The only connection allowed to use plain `http://`, and only to the address the user typed (a model on their own
 * network). Redirects are not followed, so the key never reaches another address.
 */
class UrlConnectionAiTransport : AiTransport {
    override suspend fun execute(request: AiHttpRequest): AiHttpResponse = coroutineScope {
        val uri = URI(request.url)
        require(uri.scheme in setOf("http", "https") && uri.userInfo == null && uri.fragment == null)
        val connection = withContext(Dispatchers.IO) { uri.toURL().openConnection() as HttpURLConnection }
        // A blocked read ignores cancelling; closing the connection ends it at once.
        val watcher = launch(Dispatchers.IO) { try { awaitCancellation() } finally { connection.disconnect() } }
        try { withContext(Dispatchers.IO) { exchange(connection, request) } } finally { watcher.cancel() }
    }

    private fun exchange(connection: HttpURLConnection, request: AiHttpRequest): AiHttpResponse {
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = minOf(15_000, request.timeoutMs)
            connection.readTimeout = request.timeoutMs
            connection.requestMethod = request.method
            request.headers.forEach(connection::setRequestProperty)
            request.body?.let { bytes ->
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val out = ByteArrayOutputStream()
            stream?.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_RESPONSE) throw IOException("Response too large")
                }
            }
            return AiHttpResponse(status, out.toString(Charsets.UTF_8.name()))
        } finally { connection.disconnect() }
    }

    private companion object { const val MAX_RESPONSE = 4 * 1024 * 1024 }
}

/** Looks up a host's addresses (4 or 16 bytes each). Replaced in tests; throws [IOException] when it cannot. */
fun interface AiHostResolver {
    suspend fun resolve(host: String): List<ByteArray>

    companion object {
        val SYSTEM = AiHostResolver { host -> withContext(Dispatchers.IO) { InetAddress.getAllByName(host).map { it.address } } }
    }
}

/**
 * Requests to an OpenAI-compatible service. Errors arrive as [AiException]; bodies are never logged. A plain http://
 * request goes out only when every address its host resolves to is on this device or the user's network
 * ([AiCleartext]); otherwise it fails with [AiProblem.INSECURE_ADDRESS] before anything is sent.
 */
class AiClient(
    private val transport: AiTransport = UrlConnectionAiTransport(),
    private val resolver: AiHostResolver = AiHostResolver.SYSTEM,
) {

    suspend fun models(connection: AiConnection, apiKey: String?): List<String> {
        val response = send(AiHttpRequest("GET", "${connection.baseUrl}/models", headers(apiKey, json = false), null, 15_000))
        return AiJson.models(response.body) ?: throw AiException(AiProblem.BAD_RESPONSE, response.status)
    }

    /**
     * Sends [body] (messages, tools and the like) with the model and the connection's parameters laid over it:
     * the extra parameters, then the thinking ones for [thinking].
     */
    suspend fun chat(connection: AiConnection, apiKey: String?, body: JsonObject, thinking: Boolean, timeoutMs: Int): AiReply {
        val request = request(connection, body, thinking)
        val response = send(AiHttpRequest("POST", "${connection.baseUrl}/chat/completions", headers(apiKey, json = true),
            AiJson.format.encodeToString(JsonObject.serializer(), request).toByteArray(), timeoutMs))
        return AiJson.reply(response.body) ?: throw AiException(AiProblem.BAD_RESPONSE, response.status)
    }

    /** The request body as sent, also what "view the full prompt" shows. */
    fun request(connection: AiConnection, body: JsonObject, thinking: Boolean): JsonObject {
        var request = JsonObject(mapOf("model" to JsonPrimitive(connection.model)) + body)
        request = AiJson.merge(request, AiJson.params(connection.extraParams))
        return AiJson.merge(request, AiJson.params(if (thinking) connection.thinkingOnParams else connection.thinkingOffParams))
    }

    private fun headers(apiKey: String?, json: Boolean) = buildMap {
        put("Accept", "application/json")
        // Without one, Android sends its own, which names the Android version, device model and build.
        put("User-Agent", "Valnook")
        if (json) put("Content-Type", "application/json; charset=utf-8")
        if (!apiKey.isNullOrEmpty()) put("Authorization", "Bearer $apiKey")
    }

    private suspend fun send(request: AiHttpRequest): AiHttpResponse {
        // Cancelling closes the connection, so the blocked read fails with an IOException: that stays a cancel, never
        // a network problem.
        val response = try { checkCleartext(request.url); transport.execute(request) }
            catch (_: SocketTimeoutException) { currentCoroutineContext().ensureActive(); throw AiException(AiProblem.TIMEOUT) }
            catch (_: IOException) { currentCoroutineContext().ensureActive(); throw AiException(AiProblem.OFFLINE) }
        if (response.status in 200..299) return response
        throw AiException(problemOf(response.status, response.body), response.status)
    }

    /**
     * The connection resolves the name again, so a name that changes its answer in between could still slip through;
     * that needs control of the user's DNS, and the request must still have been typed as plain http.
     */
    private suspend fun checkCleartext(url: String) {
        val uri = URI(url)
        if (!uri.scheme.equals("http", ignoreCase = true)) return
        val host = uri.host?.removePrefix("[")?.removeSuffix("]") ?: return
        val addresses = resolver.resolve(host)
        if (addresses.isEmpty() || !addresses.all(AiCleartext::addressAllowed)) throw AiException(AiProblem.INSECURE_ADDRESS)
    }

    internal companion object {
        /** What an error status means for the user; some services report an empty balance as 400 with a message. */
        fun problemOf(status: Int, body: String): AiProblem = when {
            status == 401 || status == 403 -> AiProblem.UNAUTHORIZED
            status == 402 || (status in 400..499 && body.contains("insufficient", ignoreCase = true) &&
                body.contains("balance", ignoreCase = true)) -> AiProblem.PAYMENT
            status == 404 -> AiProblem.NOT_FOUND
            status == 408 -> AiProblem.TIMEOUT
            status == 429 -> AiProblem.RATE_LIMITED
            status >= 500 -> AiProblem.SERVER
            status in 300..399 -> AiProblem.BAD_RESPONSE
            // Some services keep thinking although asked not to, then refuse a history without that thinking.
            status in 400..499 && body.contains("thinking", ignoreCase = true) &&
                body.contains("passed back", ignoreCase = true) -> AiProblem.THINKING_STILL_ON
            else -> AiProblem.REJECTED
        }
    }
}
