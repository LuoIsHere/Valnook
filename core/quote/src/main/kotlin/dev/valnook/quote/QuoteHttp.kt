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
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.io.IOException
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
    internal suspend fun get(maxBytes: Int, request: HttpRequestBuilder.() -> Unit): QuoteResponse = try {
        client.prepareGet {
            header(HttpHeaders.Accept, "application/json")
            request()
        }.execute { response ->
            val status = response.status.value
            val headers = RATE_HEADERS.mapNotNull { name -> response.headers[name]?.let { name to it } }.toMap()
            val body = if (status in 200..299) readLimited(response.bodyAsChannel(), maxBytes) else ByteArray(0)
            QuoteResponse(status, headers, body)
        }
    } catch (error: QuoteException) {
        throw error
    } catch (_: HttpRequestTimeoutException) {
        // Checked before cancellation, in case a timeout ever arrives as one.
        throw QuoteException(QuoteError.TIMEOUT)
    } catch (_: ConnectTimeoutException) {
        throw QuoteException(QuoteError.TIMEOUT)
    } catch (_: SocketTimeoutException) {
        throw QuoteException(QuoteError.TIMEOUT)
    } catch (error: CancellationException) {
        throw error
    } catch (_: UnknownHostException) {
        throw QuoteException(QuoteError.DNS)
    } catch (_: UnresolvedAddressException) {
        throw QuoteException(QuoteError.DNS)
    } catch (_: IOException) {
        throw QuoteException(QuoteError.NETWORK)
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
        /** Finnhub's limit headers; the only headers a caller ever sees. */
        const val RATE_RESET = "X-Ratelimit-Reset"
        private val RATE_HEADERS = listOf(RATE_RESET)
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
 * A price as the service wrote it, in units of 10^-5. Plain decimals only. EODHD keeps at most four places, so more
 * than five is an answer that cannot be trusted and fails; Finnhub's prices are binary floats that can carry noise in
 * the far places, so with [round] they are rounded half up to five. Returns 0 for a zero price, which callers treat
 * as no price.
 */
internal fun priceE5(raw: String, round: Boolean): Long {
    val match = PRICE.matchEntire(raw) ?: QuoteJson.fail()
    val whole = match.groupValues[1]
    var fraction = match.groupValues[2]
    var carry = 0L
    if (fraction.length > PRICE_PLACES) {
        if (!round) QuoteJson.fail()
        if (fraction[PRICE_PLACES] >= '5') carry = 1
        fraction = fraction.substring(0, PRICE_PLACES)
    }
    val units = (whole + fraction.padEnd(PRICE_PLACES, '0')).trimStart('0').ifEmpty { "0" }
    return (units.toLongOrNull() ?: QuoteJson.fail()) + carry
}

private const val PRICE_PLACES = 5
// Up to 12 whole digits keeps the value far inside a Long once moved five places.
private val PRICE = Regex("""([0-9]{1,12})(?:\.([0-9]{1,30}))?""")
