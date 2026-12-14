package co.ke.tinker.payments.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.ceil

internal fun parseRetryAfter(value: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val text = value?.trim() ?: return null
    val seconds = if (Regex("""\d+(\.\d+)?""").matches(text)) {
        text.toDouble()
    } else {
        val date = runCatching {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { isLenient = false }.parse(text)
        }.getOrNull() ?: return null
        (date.time - nowMs) / 1000.0
    }
    return if (seconds.isFinite() && seconds >= 0) ceil(seconds).toLong() else null
}

internal class HttpRequest(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

internal class HttpResponse(val status: Int, val body: String, val retryAfter: Long? = null, val serverDate: Long? = null)

internal interface HttpTransport {
    suspend fun execute(request: HttpRequest): HttpResponse
}

internal class UrlConnectionTransport : HttpTransport {
    override suspend fun execute(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = request.method
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (request.body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(request.body.toByteArray()) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            HttpResponse(status, stream?.use { it.readBytes().decodeToString() }.orEmpty(), parseRetryAfter(connection.getHeaderField("Retry-After")), connection.date.takeIf { it > 0 })
        } finally {
            connection.disconnect()
        }
    }
}

internal class Reply(val status: Int, val data: JSONObject, val retryAfter: Long? = null, val serverDate: Long? = null)

internal class Identity(var anonymousId: String, var token: String?, var tokenProvider: (suspend () -> String)? = null)

internal class ApiClient(
    private val baseUrl: String,
    private val publicKey: String,
    private val sdkVersion: String,
    private val transport: HttpTransport,
    private val identity: Identity,
    private val log: (String) -> Unit,
    private val onTokenRefreshed: (String) -> Unit = {},
) {
    private val refreshLock = Mutex()
    private var refreshed: Pair<String, String?>? = null

    suspend fun call(method: String, path: String, body: JSONObject? = null, login: Boolean = false): JSONObject =
        execute(method, path, body, login).data

    suspend fun execute(
        method: String,
        path: String,
        body: JSONObject? = null,
        login: Boolean = false,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Reply {
        val sent = identity.token
        return try {
            send(method, path, body, login, extraHeaders)
        } catch (e: ApiError) {
            val provider = identity.tokenProvider
            if (e.httpStatus != 401 || sent == null || provider == null) throw e
            refreshLock.withLock {
                val current = identity.token
                when {
                    current == sent -> {
                        val token = provider()
                        if (identity.token != sent || identity.tokenProvider !== provider) throw e
                        identity.token = token
                        refreshed = sent to token
                        onTokenRefreshed(token)
                    }
                    refreshed != sent to current -> throw e
                }
            }
            send(method, path, body, login, extraHeaders)
        }
    }

    private suspend fun send(method: String, path: String, body: JSONObject?, login: Boolean, extraHeaders: Map<String, String>): Reply {
        val headers = mutableMapOf(
            "X-Public-Key" to publicKey,
            "X-Tinker-SDK" to "android/$sdkVersion",
            "Accept" to "application/json",
        )
        headers += extraHeaders
        if (body != null) headers["Content-Type"] = "application/json"
        identity.token?.let { headers["Authorization"] = "Bearer $it" }
        if (identity.token == null || login) headers["X-Anonymous-Id"] = identity.anonymousId

        log("$method $path")
        val response = try {
            transport.execute(HttpRequest(method, baseUrl + path, headers, body?.toString()))
        } catch (e: IOException) {
            throw NetworkError(e)
        }
        log("$method $path -> ${response.status}")
        return Reply(response.status, decode(response), response.retryAfter, response.serverDate)
    }

    private fun decode(response: HttpResponse): JSONObject {
        val json = try {
            if (response.body.isBlank()) JSONObject() else JSONObject(response.body)
        } catch (e: JSONException) {
            throw ApiError(response.status, if (response.status >= 400) null else "INVALID_RESPONSE", "Unknown error", retryAfter = response.retryAfter)
        }
        if (response.status >= 400 || json.optBoolean("success", true).not()) {
            val error = json.optJSONObject("error")
            throw ApiError(
                response.status,
                error?.optString("code")?.takeIf { it.isNotEmpty() },
                error?.optString("message")?.takeIf { it.isNotEmpty() } ?: json.optString("message", "Unknown error"),
                json.optJSONObject("meta")?.optString("request_id")?.takeIf { it.isNotEmpty() },
                response.retryAfter,
            )
        }
        return if (json.has("success")) json.optJSONObject("data") ?: JSONObject() else json
    }
}
