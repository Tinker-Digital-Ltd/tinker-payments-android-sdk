package co.ke.tinker.payments.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ApiClientTest {
    private val transport = FakeTransport()
    private val identity = Identity("\$anonymous:6f1c1c3e-0f4b-4d8a-9a3e-2b7f6c0d9a11", null)
    private val logs = mutableListOf<String>()
    private val api = ApiClient("https://sandbox-api.tinkerpayments.com/v1/", "pk_test_abc", "0.1.0", transport, identity, log = { logs += it })

    @Test
    fun baseUrlFollowsTheKey() {
        assertEquals("https://api.tinkerpayments.com/v1/", resolveBaseUrl("pk_live_x", null))
        assertEquals("https://sandbox-api.tinkerpayments.com/v1/", resolveBaseUrl("pk_test_x", ""))
        assertEquals("http://10.0.2.2:8080/v1/", resolveBaseUrl("pk_test_x", "http://10.0.2.2:8080"))
        assertEquals("http://10.0.2.2:8080/v1/", resolveBaseUrl("pk_live_x", "http://10.0.2.2:8080/v1/"))
    }

    @Test
    fun anonymousRequestsSendTheAnonymousIdAndNoAuthorization() = runBlocking {
        transport.on("GET client/customer", 200, fixture("customer_anonymous.json"))
        api.call("GET", "client/customer")
        val request = transport.requests.single()
        assertEquals("https://sandbox-api.tinkerpayments.com/v1/client/customer", request.url)
        assertEquals("pk_test_abc", request.headers["X-Public-Key"])
        assertEquals("android/0.1.0", request.headers["X-Tinker-SDK"])
        assertEquals(identity.anonymousId, request.headers["X-Anonymous-Id"])
        assertFalse(request.headers.containsKey("Authorization"))
    }

    @Test
    fun identifiedRequestsSendOnlyTheBearerToken() = runBlocking {
        identity.token = "customer-token"
        transport.on("GET client/customer", 200, fixture("customer_pro.json"))
        api.call("GET", "client/customer")
        val headers = transport.requests.single().headers
        assertEquals("Bearer customer-token", headers["Authorization"])
        assertFalse(headers.containsKey("X-Anonymous-Id"))
    }

    @Test
    fun loginSendsBothAndNeverLogsTheToken() = runBlocking {
        identity.token = "customer-token"
        transport.on("POST client/login", 200, fixture("customer_pro.json"))
        api.call("POST", "client/login", org.json.JSONObject(), login = true)
        val headers = transport.requests.single().headers
        assertEquals("Bearer customer-token", headers["Authorization"])
        assertEquals(identity.anonymousId, headers["X-Anonymous-Id"])
        assertEquals("application/json", headers["Content-Type"])
        assertTrue(logs.none { "customer-token" in it })
    }

    @Test
    fun unwrapsTheEnvelope() = runBlocking {
        transport.on("GET client/customer", 200, fixture("customer_pro.json"))
        val info = parseCustomerInfo(api.call("GET", "client/customer"))
        assertEquals("user_42", info.externalCustomerId)
        assertEquals("0b2f3c1e-7a44-5c1d-8f6e-1d2c3b4a5e6f", info.appAccountToken)
        assertEquals(true, info.entitlements.active["pro"]?.isActive)
        assertEquals("pro:monthly", info.entitlements.active["pro"]?.productIdentifier)
        assertEquals("GPA.1", info.nonSubscriptionTransactions.single().id)
        assertNull(info.attributes["nickname"])
        assertEquals("annual", info.attributes["plan_hint"])
    }

    @Test
    fun decodesBackendErrors() = runBlocking {
        transport.on("POST client/purchases", 400, fixture("error_mismatch.json"))
        try {
            api.call("POST", "client/purchases", org.json.JSONObject())
            fail()
        } catch (e: ApiError) {
            assertEquals(400, e.httpStatus)
            assertEquals("STORE_PRODUCT_MISMATCH", e.code)
            assertTrue(e.message!!.startsWith("The purchase is for another base plan To fix:"))
            assertTrue(e.message!!.endsWith("(HTTP 400, STORE_PRODUCT_MISMATCH, request ID req_9)"))
            assertEquals("req_9", e.requestId)
        }
    }

    @Test
    fun nonJsonErrorsStillBecomeApiErrors() = runBlocking {
        transport.on("GET client/customer", 502, "<html>bad gateway</html>")
        try {
            api.call("GET", "client/customer")
            fail()
        } catch (e: ApiError) {
            assertEquals(502, e.httpStatus)
            assertNull(e.code)
        }
    }

    @Test
    fun ioFailuresBecomeNetworkErrors() = runBlocking {
        transport.offline = true
        transport.on("GET client/customer", 200, "{}")
        try {
            api.call("GET", "client/customer")
            fail()
        } catch (e: NetworkError) {
            assertTrue(e.message!!.contains("offline"))
        }
    }
}
