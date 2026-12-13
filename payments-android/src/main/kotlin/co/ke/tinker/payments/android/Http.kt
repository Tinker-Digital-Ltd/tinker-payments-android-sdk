package co.ke.tinker.payments.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal class HttpRequest(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

internal class HttpResponse(val status: Int, val body: String)

internal interface HttpTransport {
    /** Throws [IOException] when the server cannot be reached. */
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
            HttpResponse(status, stream?.use { it.readBytes().decodeToString() }.orEmpty())
        } finally {
            connection.disconnect()
        }
    }
}

internal class Reply(val status: Int, val data: JSONObject)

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
    suspend fun call(method: String, path: String, body: JSONObject? = null, login: Boolean = false): JSONObject =
        execute(method, path, body, login).data

    /**
     * Returns the envelope's `data` with the HTTP status. [login] sends the anonymous ID next to the token.
     * An identified customer's 401 asks the token provider for a new token once and retries once.
     */
    suspend fun execute(
        method: String,
        path: String,
        body: JSONObject? = null,
        login: Boolean = false,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Reply = try {
        send(method, path, body, login, extraHeaders)
    } catch (e: ApiError) {
        val provider = identity.tokenProvider
        if (e.httpStatus != 401 || identity.token == null || provider == null) throw e
        val token = provider()
        identity.token = token
        onTokenRefreshed(token)
        send(method, path, body, login, extraHeaders)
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
        return Reply(response.status, decode(response))
    }

    private fun decode(response: HttpResponse): JSONObject {
        val json = try {
            if (response.body.isBlank()) JSONObject() else JSONObject(response.body)
        } catch (e: JSONException) {
            throw ApiError(response.status, if (response.status >= 400) null else "INVALID_RESPONSE", "Unknown error")
        }
        if (response.status >= 400 || json.optBoolean("success", true).not()) {
            val error = json.optJSONObject("error")
            throw ApiError(
                response.status,
                error?.optString("code")?.takeIf { it.isNotEmpty() },
                error?.optString("message")?.takeIf { it.isNotEmpty() } ?: json.optString("message", "Unknown error"),
                json.optJSONObject("meta")?.optString("request_id")?.takeIf { it.isNotEmpty() },
            )
        }
        return if (json.has("success")) json.optJSONObject("data") ?: JSONObject() else json
    }
}
