package co.ke.tinker.payments.android

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetSocketAddress

class UrlConnectionTransportTest {
    @Test
    fun sendsHeadersAndBodyAndReadsErrorBodies() = runBlocking {
        var seenKey: String? = null
        var seenBody: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/client/purchases") { exchange ->
            seenKey = exchange.requestHeaders.getFirst("X-Public-Key")
            seenBody = exchange.requestBody.readBytes().decodeToString()
            val body = fixture("error_mismatch.json").toByteArray()
            exchange.responseHeaders.add("Retry-After", "7")
            exchange.sendResponseHeaders(400, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1/client/purchases"
            val response = UrlConnectionTransport().execute(HttpRequest("POST", url, mapOf("X-Public-Key" to "pk_test_abc"), """{"a":1}"""))
            assertEquals(400, response.status)
            assertEquals(7L, response.retryAfter)
            assertEquals("pk_test_abc", seenKey)
            assertEquals("""{"a":1}""", seenBody)
            assertEquals(true, response.body.contains("STORE_PRODUCT_MISMATCH"))
        } finally {
            server.stop(0)
        }
    }
}
