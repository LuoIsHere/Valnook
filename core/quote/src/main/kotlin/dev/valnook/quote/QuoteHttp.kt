package dev.valnook.quote

import dev.valnook.domain.quote.QuoteError
import dev.valnook.domain.quote.QuoteException
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.fromHttpToGmtDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A successful answer's status and body. Its text names neither the address asked nor the key. */
internal class QuoteResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    /**
     * The service's own time when it answered, from the `Date` header; null without one. Whether a close is final is
     * decided by it, as the device's clock can be wrong.
     */
    val servedAtMs: Long? = headers[HttpHeaders.Date]?.let { runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull() }

    override fun toString() = "QuoteResponse(status=$status)"
}

/**
 * The one HTTP client both price services share. Redirects are not followed, no logging plugin is installed and no
 * exception carries the request, because EODHD's key is part of its address: nothing a request does may end up in a
 * log, a crash text or a message on screen. Tests pass a mock engine; there is no switch for the addresses.
 */
class QuoteHttp(engine: HttpClientEngine = CIO.create()) : AutoCloseable {
    private val client = HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 20_000
            requestTimeoutMillis = 30_000
        }
        install(UserAgent) { agent = "Valnook" }
    }

    /**
     * Sends a GET built by [request] and reads at most [maxBytes] of a 2xx body; an error status is returned with an
     * empty body, since only the status decides the error. Throws [QuoteException] for a failed connection or a body
     * that is too large, and nothing else except cancellation.
     */
    internal suspend fun get(maxBytes: Int, request: HttpRequestBuilder.() -> Unit): QuoteResponse = runCatching {
        client.prepareGet {
            header(HttpHeaders.Accept, "application/json")
            request()
        }.execute { response ->
            val status = response.status.value
            val headers = KEPT_HEADERS.mapNotNull { name -> response.headers[name]?.let { name to it } }.toMap()
            val body = if (status in 200..299) readLimited(response.bodyAsChannel(), maxBytes) else ByteArray(0)
            QuoteResponse(status, headers, body)
        }
    }.getOrElse { throw failure(it) }

    /**
     * What [error] is to callers. Anything not told apart (a certificate that does not check out, a header the engine
     * refuses) is a connection that failed: passed on as it came, its text could name the address or the key.
     */
    private fun failure(error: Throwable): Throwable = when (error) {
        is QuoteException -> error
        // Checked before cancellation, in case a timeout ever arrives as one.
        is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException ->
            QuoteException(QuoteError.TIMEOUT)
        is CancellationException, is Error -> error
        is UnknownHostException, is UnresolvedAddressException -> QuoteException(QuoteError.DNS)
        else -> QuoteException(QuoteError.NETWORK)
    }

    override fun close() = client.close()

    private suspend fun readLimited(channel: ByteReadChannel, maxBytes: Int): ByteArray {
        val memory = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val size = channel.readAvailable(buffer, 0, buffer.size)
            if (size < 0) break
            if (memory.size() + size > maxBytes) throw QuoteException(QuoteError.PARSE)
            memory.write(buffer, 0, size)
        }
        return memory.toByteArray()
    }

    internal companion object {
        /** When Finnhub's limit for this minute ends. */
        const val RATE_RESET = "X-Ratelimit-Reset"
        /** The only headers a caller ever sees. */
        private val KEPT_HEADERS = listOf(RATE_RESET, HttpHeaders.Date)
    }
}

/** What both services' statuses mean; the few codes a service uses its own way are mapped before this is asked. */
internal fun statusError(status: Int): QuoteError = when {
    status == 401 -> QuoteError.KEY_INVALID
    status == 403 -> QuoteError.NOT_COVERED
    status == 429 -> QuoteError.RATE_LIMITED
    status in 400..499 -> QuoteError.CLIENT
    // Redirects are not followed, so a 3xx counts as a server fault.
    else -> QuoteError.SERVER
}

/** Reading answers: any shape other than the expected one is a [QuoteError.PARSE], never a crash. */
internal object QuoteJson {
    fun parse(body: ByteArray): JsonElement = try {
        Json.parseToJsonElement(body.decodeToString(throwOnInvalidSequence = true))
    } catch (_: SerializationException) {
        fail()
    } catch (_: CharacterCodingException) {
        fail()
    }

    /**
     * The elements of the array [body] holds, each read only when it is asked for: a long history as one tree would
     * take many times its own size in memory.
     */
    fun elements(body: ByteArray): Sequence<JsonElement> = sequence {
        var at = skipSpace(body, 0)
        if (body.getOrNull(at) != '['.code.toByte()) fail()
        at = skipSpace(body, at + 1)
        if (body.getOrNull(at) == ']'.code.toByte()) at++ else while (true) {
            val end = elementEnd(body, at)
            yield(parse(body.copyOfRange(at, end)))
            at = end + 1
            if (body[end] == ']'.code.toByte()) break
        }
        if (skipSpace(body, at) != body.size) fail()
    }

    private fun skipSpace(body: ByteArray, from: Int): Int {
        var at = from
        while (at < body.size && body[at].toInt().toChar() in " \t\r\n") at++
        return at
    }

    /** Where the comma or bracket that ends the array element starting at [from] is. Every byte looked at is ASCII. */
    private fun elementEnd(body: ByteArray, from: Int): Int {
        var depth = 0
        var quoted = false
        var at = from
        while (at < body.size) {
            val char = body[at].toInt().toChar()
            when {
                quoted -> if (char == '\\') at++ else if (char == '"') quoted = false
                char == '"' -> quoted = true
                char == '{' || char == '[' -> depth++
                depth == 0 && (char == ',' || char == ']') -> return at
                char == '}' || char == ']' -> depth--
            }
            at++
        }
        fail()
    }

    fun obj(element: JsonElement?): JsonObject = element as? JsonObject ?: fail()

    /** A string field; null when it is missing or JSON null. */
    fun text(row: JsonObject, key: String): String? = when (val value = row[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (value.isString) value.content else fail()
        else -> fail()
    }

    /** A number field's original text, so prices never pass through Double; null when missing or JSON null. */
    fun number(row: JsonObject, key: String): String? = when (val value = row[key]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (value.isString) fail() else value.content
        else -> fail()
    }

    fun int(row: JsonObject, key: String): Int? = number(row, key)?.let { it.toIntOrNull() ?: fail() }

    fun long(row: JsonObject, key: String): Long? = number(row, key)?.let { it.toLongOrNull() ?: fail() }

    fun fail(): Nothing = throw QuoteException(QuoteError.PARSE)
}

/**
 * A price as the service wrote it, in units of 10^-5, rounded half up: cheap shares, currencies and coins are quoted
 * to more places than the app keeps, and Finnhub's prices are binary floats that carry noise in the far ones. Plain
 * and scientific notation are read; a negative price or any other text is [QuoteError.PARSE]. Returns 0 for a zero
 * price or one too small to keep, which callers treat as no price.
 */
internal fun priceE5(raw: String): Long {
    val match = PRICE.matchEntire(raw) ?: QuoteJson.fail()
    val (whole, fraction, exponent) = match.destructured
    val digits = whole + fraction
    // How many of the digits stand before the point once the price is moved five places.
    val kept = whole.length + (if (exponent.isEmpty()) 0 else exponent.toInt()) + PRICE_PLACES
    if (kept < 0) return 0
    val units = digits.take(kept).padEnd(kept, '0').trimStart('0')
    if (units.length > MAX_PRICE_DIGITS) QuoteJson.fail()
    val carry = if ((digits.getOrNull(kept) ?: '0') >= '5') 1 else 0
    return units.ifEmpty { "0" }.toLong() + carry
}

private const val PRICE_PLACES = 5
// Twelve whole digits and the five places: far inside a Long.
private const val MAX_PRICE_DIGITS = 17
private val PRICE = Regex("""([0-9]{1,30})(?:\.([0-9]{1,30}))?(?:[eE]([+-]?[0-9]{1,2}))?""")
