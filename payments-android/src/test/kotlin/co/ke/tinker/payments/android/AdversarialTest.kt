package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AdversarialTest {
    private val activity = Activity()

    @get:Rule
    val folder = TemporaryFolder()

    private suspend fun Harness.pkg(identifier: String): Package {
        billing.available = playCatalog()
        return core.offerings().current!!.packages.first { it.identifier == identifier }
    }

    private fun Harness.purchaseBodies() = transport.requestsTo("POST client/purchases").indices.map { transport.bodyOf("POST client/purchases", it) }

    @Test
    fun aTokenRefreshFinishingAfterLogOutDoesNotRestoreTheOldIdentity() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        h.transport.on("GET client/customer", 401, fixture("error_token_invalid.json"))
        h.transport.then("GET client/customer", 200, fixture("customer_pro.json"))
        val refreshed = CompletableDeferred<String>()
        var calls = 0
        h.core.logIn { if (++calls == 1) "tok-1" else refreshed.await() }

        val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.customerInfo() } }
        h.core.logOut()
        refreshed.complete("tok-2")
        pending.await()

        assertNull(h.store.get("customer_token"))
        h.core.customerInfo()
        val last = h.transport.requests.last().headers
        assertNull(last["Authorization"])
        assertTrue(last.containsKey("X-Anonymous-Id"))
    }

    @Test
    fun closingTheCoreFailsACheckoutInsteadOfHangingIt() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.pkg("monthly")
        h.billing.respond = false
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }
        }
        h.core.close()
        advanceUntilIdle()
        assertTrue(pending.isCompleted)
        assertTrue(pending.await().exceptionOrNull() is BillingUnavailableError)
    }

    @Test
    fun aSlowUpdatesCollectorNeverBlocksTheSdk() = runTest {
        val h = Harness(eagerScope())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.updates.collect { awaitCancellation() } }
        withTimeout(1_000) { repeat(5) { h.core.customerInfo() } }
    }

    @Test
    fun aTestStorePackageCannotBePurchasedWithALiveKey() = runTest {
        val sandbox = Harness(eagerScope(), key = "pk_test_abc")
        val testPackage = sandbox.core.offerings().current!!.packages.first()
        assertTrue(testPackage.isAvailable)
        val live = Harness(eagerScope())
        try {
            live.core.purchase(activity, testPackage, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: ProductUnavailableError) {
            assertTrue(live.testStore.asked.isEmpty())
        }
        assertTrue(live.transport.requestsTo("POST client/purchases").isEmpty())
    }

    @Test
    fun aSyncRacingALiveCheckoutDoesNotPostItWithoutTheOffering() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.pkg("monthly")
        h.billing.owned = listOf(purchase("tok-pro", "pro"))
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, h.billing.owned)
        h.billing.duringLaunch = { h.billing.onConnected() }
        h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        advanceUntilIdle()
        assertTrue(h.purchaseBodies().all { it.has("presented_offering_id") })
    }

    @Test
    fun buyingAnAlreadyOwnedProductPostsTheOwnedPurchase() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.pkg("monthly")
        h.billing.launchCode = BillingResponseCode.ITEM_ALREADY_OWNED
        h.billing.owned = listOf(purchase("tok-own", "pro"))
        try {
            h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: BillingUnavailableError) {
            assertEquals(BillingResponseCode.ITEM_ALREADY_OWNED, e.responseCode)
        }
        assertEquals(listOf("tok-own"), h.purchaseBodies().map { it.getString("purchase_token") })
    }

    @Test
    fun anUnpostedPurchaseIsPostedAgainAfterLogIn() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.pkg("monthly")
        h.billing.owned = listOf(purchase("tok-x", "pro"))
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, h.billing.owned)
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.transport.then("POST client/purchases", 200, fixture("customer_pro.json"))
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        runCatching { h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }

        h.core.logIn("tok-1")
        advanceUntilIdle()

        val posts = h.transport.requestsTo("POST client/purchases")
        assertEquals(2, posts.size)
        assertEquals("Bearer tok-1", posts.last().headers["Authorization"])
    }

    @Test
    fun aDeferredReplacementThatReturnsNoPurchaseDoesNotHangOrLockCheckouts() = runTest {
        val h = Harness(eagerScope())
        val annual = h.pkg("annual")
        val monthly = h.core.offerings().current!!.packages.first { it.identifier == "monthly" }
        h.billing.owned = listOf(purchase("tok-old", "pro", acknowledged = true))
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, emptyList())
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, annual, monthly, ReplacementMode.DEFERRED) }
        advanceUntilIdle()
        assertTrue(result.isCompleted)
        assertEquals(PurchaseResult.Pending, result.await())
    }

    @Test
    fun offeringsOfThePreviousCustomerAreNotServedAfterLogOut() = runTest {
        val h = Harness(eagerScope())
        h.pkg("monthly")
        h.core.logOut()
        h.core.packageFor("default", "monthly")
        assertEquals(2, h.transport.requestsTo("GET client/offerings").size)
    }

    @Test
    fun aNonJsonServerErrorKeepsItsRetryAfter() = runTest {
        val transport = FakeTransport()
        transport.on("POST x", 503, "<html>busy</html>", retryAfter = 7)
        val api = ApiClient("https://x/v1/", "pk_test_abc", "0.1.0", transport, Identity("a", null), {})
        try {
            api.call("POST", "x")
            fail()
        } catch (e: ApiError) {
            assertEquals(7L, e.retryAfter)
        }
    }

    @Test
    fun aStoreThatCannotWriteKeepsWorkingInMemory() {
        val store = FileStore(File(folder.root, "missing/dir/store.json"))
        store.put("customer_token", "tok")
        assertEquals("tok", store.get("customer_token"))
    }
}
