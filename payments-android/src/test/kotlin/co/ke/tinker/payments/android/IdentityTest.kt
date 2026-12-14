package co.ke.tinker.payments.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class IdentityTest {
    private val anonymousFormat = Regex("^\\\$anonymous:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    @Test
    fun anonymousIdIsCreatedOnceAndPersisted() = runTest {
        val first = Harness(eagerScope())
        first.core.customerInfo()
        val id = first.transport.requests.single().headers["X-Anonymous-Id"]!!
        assertTrue(anonymousFormat.matches(id))

        val second = TinkerCore("pk_test_abc", null, "0.1.0", first.transport, first.billing, first.page, first.wallet, first.testStore, first.store, eagerScope(), first.paywall) {}
        second.customerInfo()
        assertEquals(id, first.transport.requests.last().headers["X-Anonymous-Id"])
    }

    @Test
    fun logInMergesAndThenUsesOnlyTheToken() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        h.transport.on("GET client/customer", 200, fixture("customer_pro.json"))
        val anonymousId = h.store.get("anonymous_id")!!

        val info = h.core.logIn("tok-1")
        assertEquals("user_42", info.externalCustomerId)
        val login = h.transport.requestsTo("POST client/login").single().headers
        assertEquals("Bearer tok-1", login["Authorization"])
        assertEquals(anonymousId, login["X-Anonymous-Id"])
        assertEquals("tok-1", h.store.get("customer_token"))

        h.core.customerInfo()
        val after = h.transport.requestsTo("GET client/customer").single().headers
        assertEquals("Bearer tok-1", after["Authorization"])
        assertFalse(after.containsKey("X-Anonymous-Id"))
    }

    @Test
    fun failedLogInKeepsTheAnonymousCustomer() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 401, fixture("error_token_invalid.json"))
        try {
            h.core.logIn("bad")
            fail()
        } catch (e: ApiError) {
            assertEquals("TOKEN_INVALID", e.code)
        }
        assertNull(h.store.get("customer_token"))
        h.core.customerInfo()
        assertTrue(h.transport.requestsTo("GET client/customer").single().headers.containsKey("X-Anonymous-Id"))
    }

    @Test
    fun logOutStartsANewAnonymousCustomer() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        val before = h.store.get("anonymous_id")
        h.core.logIn("tok-1")
        h.core.logOut()

        val after = h.store.get("anonymous_id")
        assertNotEquals(before, after)
        assertNull(h.store.get("customer_token"))
        assertNull(h.store.get("customer_info"))
        h.core.customerInfo()
        val headers = h.transport.requestsTo("GET client/customer").single().headers
        assertEquals(after, headers["X-Anonymous-Id"])
        assertFalse(headers.containsKey("Authorization"))
    }

    @Test
    fun aStoredTokenSurvivesARestart() = runTest {
        val h = Harness(eagerScope())
        h.store.put("customer_token", "tok-stored")
        val core = TinkerCore("pk_test_abc", null, "0.1.0", h.transport, h.billing, h.page, h.wallet, h.testStore, h.store, eagerScope(), h.paywall) {}
        core.customerInfo()
        assertEquals("Bearer tok-stored", h.transport.requests.last().headers["Authorization"])
    }

    private val unauthorized = fixture("error_token_invalid.json")

    @Test
    fun providerIsCalledOnceOn401AndTheRequestRetried() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        var calls = 0
        h.core.logIn { "tok-${++calls}" }
        assertEquals(1, calls)
        h.transport.on("GET client/customer", 401, unauthorized)
        h.transport.then("GET client/customer", 200, fixture("customer_pro.json"))

        h.core.customerInfo()

        assertEquals(2, calls)
        val sent = h.transport.requestsTo("GET client/customer").map { it.headers["Authorization"] }
        assertEquals(listOf("Bearer tok-1", "Bearer tok-2"), sent)
        assertEquals("tok-2", h.store.get("customer_token"))
    }

    @Test
    fun aSecond401IsNotRetried() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        var calls = 0
        h.core.logIn { "tok-${++calls}" }
        h.transport.on("GET client/customer", 401, unauthorized)
        try {
            h.core.customerInfo()
            fail()
        } catch (e: ApiError) {
            assertEquals(401, e.httpStatus)
        }
        assertEquals(2, calls)
        assertEquals(2, h.transport.requestsTo("GET client/customer").size)
    }

    @Test
    fun aFixedTokenIsNotRefreshedAndAnonymousCustomersAreNotRetried() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("GET client/customer", 401, unauthorized)
        try {
            h.core.customerInfo()
            fail()
        } catch (e: ApiError) {
        }
        assertEquals(1, h.transport.requestsTo("GET client/customer").size)

        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        h.core.logIn("fixed")
        try {
            h.core.customerInfo()
            fail()
        } catch (e: ApiError) {
        }
        assertEquals(2, h.transport.requestsTo("GET client/customer").size)
    }
}
