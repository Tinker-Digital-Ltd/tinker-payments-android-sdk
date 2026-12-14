package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HardeningTest {
    private val activity = Activity()

    @get:Rule
    val folder = TemporaryFolder()

    private suspend fun Harness.pkg(identifier: String): Package {
        billing.available = playCatalog()
        return core.offerings().current!!.packages.first { it.identifier == identifier }
    }

    private fun Harness.bodies(route: String = "POST client/purchases") = transport.requestsTo(route).indices.map { transport.bodyOf(route, it) }

    @Test
    fun setupResumesExactlyOnceInEveryCallbackOrder() = runTest {
        assertEquals(BillingResponseCode.SERVICE_DISCONNECTED, awaitSetup(1_000) { _, disconnected -> disconnected() })
        assertEquals(BillingResponseCode.OK, awaitSetup(1_000) { finished, disconnected -> finished(BillingResponseCode.OK); disconnected() })
        assertEquals(BillingResponseCode.OK, awaitSetup(1_000) { finished, _ -> finished(BillingResponseCode.OK); finished(BillingResponseCode.ERROR) })
        assertEquals(BillingResponseCode.SERVICE_TIMEOUT, awaitSetup(1_000) { _, _ -> })
    }

    @Test
    fun googlePaySheetsRunOneAtATimeAndCancellationKeepsTheNextOnesResult() = runTest {
        val relay = SheetRelay()
        val started = mutableListOf<Int>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { relay.run { started += 1 } }
        val second = async(start = CoroutineStart.UNDISPATCHED) { relay.run { started += 2 } }
        assertEquals(listOf(1), started)
        first.cancel()
        advanceUntilIdle()
        assertEquals(listOf(1, 2), started)
        relay.current()!!.complete("two")
        assertEquals("two", second.await())
        assertNull(relay.current())
    }

    @Test
    fun totalPriceUsesTheCurrencysMinorUnits() {
        fun price(amount: String, currency: String) =
            JSONObject(paymentDataRequest("pk", amount, currency, "US", "x")).getJSONObject("transactionInfo").getString("totalPrice")
        assertEquals("1000", price("1000", "JPY"))
        assertEquals("1.234", price("1.234", "KWD"))
        assertEquals("25.00", price("25", "USD"))
    }

    private fun offlineInfo(h: Harness, expiration: String): String {
        val data = JSONObject(fixture("customer_pro.json")).getJSONObject("data")
        val pro = data.getJSONObject("entitlements").getJSONObject("active").getJSONObject("pro")
        pro.put("expiration_date", expiration)
        data.getJSONObject("entitlements").put("all", JSONObject().put("pro", pro))
        return data.toString()
    }

    @Test
    fun anUnparseableExpiryIsNotActiveOffline() = runTest {
        val h = Harness(eagerScope())
        h.transport.offline = true
        h.store.put("customer_info", offlineInfo(h, "next tuesday"))
        assertFalse(h.core.isEntitled("pro"))
    }

    @Test
    fun aClockMovedBackDoesNotExtendOfflineAccess() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("GET client/customer", 200, """{"success":true,"data":${offlineInfo(h, "2999-01-01T00:00:00Z")}}""")
        h.transport.date = 32_503_680_000_000L
        assertTrue(h.core.customerInfo().entitlements.all["pro"]!!.isActive)
        h.transport.offline = true
        assertFalse(h.core.isEntitled("pro"))
    }

    private val googlePay = PaymentMethod("google_pay", "Google Pay", emptyList(), "wallet")
    private val target = productTarget("96c3872f-573d-4864-8dd0-6c676d88c1d7")
    private val paymentId = "4ec953c1-887c-5859-9877-a4d023f920e3"

    @Test
    fun aRetriedPayAfterALostConfirmReusesThePaymentAndDoesNotConfirmAgain() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_anonymous.json"))
        h.core.logIn("tok-1")
        h.transport.on("POST client/payments", 201, fixture("payment_wallet.json"))
        h.wallet.paymentData = """{"paymentMethodData":{"tokenizationData":{"token":"{\"id\":\"tok_123\"}"}}}"""
        h.transport.on("POST payment_methods", 200, """{"id":"pm_1"}""")
        h.transport.on("POST payment_intents/pi_3Abc/confirm", -1, "")
        h.transport.on("GET payment_intents/pi_3Abc?client_secret=pi_3Abc_secret_xyz", -1, "")
        h.transport.then("GET payment_intents/pi_3Abc?client_secret=pi_3Abc_secret_xyz", -1, "")
        h.transport.then("GET payment_intents/pi_3Abc?client_secret=pi_3Abc_secret_xyz", 200, """{"status":"succeeded"}""")
        h.transport.on("GET client/payments/$paymentId", 200, fixture("payment_status_success.json"))
        h.transport.on("GET client/customer", 200, fixture("customer_pro.json"))

        try {
            h.core.pay.pay(activity, target, googlePay, PaymentDetails())
            throw AssertionError("expected a network error")
        } catch (e: NetworkError) {
        }
        val result = h.core.pay.pay(activity, target, googlePay, PaymentDetails())

        assertTrue(result is PaymentResult.Success)
        assertEquals(1, h.transport.requestsTo("POST payment_intents/pi_3Abc/confirm").size)
        assertEquals(1, h.wallet.requests.size)
        assertEquals(1, h.transport.requestsTo("POST client/payments").map { it.headers["Idempotency-Key"] }.toSet().size)
    }

    @Test
    fun aPurchaseWithSeveralProductsPostsEachOne() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.pkg("monthly")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(StorePurchase("tok", listOf("pro", "coins_100"), Purchase.PurchaseState.PURCHASED, false)))
        h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        val bodies = h.bodies()
        assertEquals(listOf("pro:monthly", "coins_100"), bodies.map { it.getString("store_product_id") })
        assertTrue(bodies.all { it.getString("purchase_token") == "tok" })
        assertTrue(bodies[0].has("presented_offering_id"))
        assertFalse(bodies[1].has("presented_offering_id"))
    }

    @Test
    fun restoreListsEveryProductOfAPurchase() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = listOf(StorePurchase("tok", listOf("pro", "coins_100"), Purchase.PurchaseState.PURCHASED, true))
        h.core.restorePurchases()
        val entries = h.transport.bodyOf("POST client/purchases/restore").getJSONArray("purchases")
        assertEquals(listOf("pro", "coins_100"), List(entries.length()) { entries.getJSONObject(it).getString("store_product_id") })
    }

    @Test
    fun aCorruptStoreFileRecoversFromTheLastGoodCopy() {
        val file = File(folder.root, "store.json")
        FileStore(file).apply {
            put("anonymous_id", "a1")
            put("customer_token", "t1")
        }
        file.writeText("{corrupt")
        val recovered = FileStore(file)
        assertEquals("a1", recovered.get("anonymous_id"))
        recovered.put("customer_token", "t2")
        file.delete()
        assertEquals("a1", FileStore(file).get("anonymous_id"))
    }

    @Test
    fun parallelUnauthorizedCallsRefreshTheTokenOnce() = runTest {
        val transport = object : HttpTransport {
            override suspend fun execute(request: HttpRequest) =
                if (request.headers["Authorization"] == "Bearer old") HttpResponse(401, fixture("error_token_invalid.json"))
                else HttpResponse(200, fixture("customer_pro.json"))
        }
        val gate = CompletableDeferred<String>()
        var calls = 0
        val provider: suspend () -> String = { calls++; gate.await() }
        val api = ApiClient("https://x/v1/", "pk_test_abc", "0.1.0", transport, Identity("a", "old", provider), {})
        val results = List(3) { async(start = CoroutineStart.UNDISPATCHED) { api.call("GET", "client/customer") } }
        gate.complete("new")
        results.awaitAll()
        assertEquals(1, calls)
    }

    @Test
    fun aPermanentPostFailureIsNotRetried() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.pkg("monthly")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-x", "pro")))
        h.transport.on("POST client/purchases", 409, """{"success":false,"error":{"code":"ACCOUNT_TOKEN_MISMATCH","message":"other customer"}}""")
        runCatching { h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }
        advanceTimeBy(3_600_000)
        assertEquals(1, h.transport.requestsTo("POST client/purchases").size)
    }

    @Test
    fun anUnpostedPurchaseIsPostedAfterTheNextSuccessfulCallEvenWhenRetriesAreSpent() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.pkg("monthly")
        h.billing.owned = listOf(purchase("tok-x", "pro"))
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, h.billing.owned)
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"x"}}""")
        runCatching { h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }
        advanceTimeBy(3_600_000)
        assertEquals(4, h.transport.requestsTo("POST client/purchases").size)

        h.transport.on("POST client/purchases", 200, fixture("customer_pro.json"))
        h.core.customerInfo()
        advanceUntilIdle()
        assertEquals(5, h.transport.requestsTo("POST client/purchases").size)
    }

    @Test
    fun resyncPostsUnacknowledgedPurchases() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = listOf(purchase("tok-y", "coins_100"))
        h.core.resync()
        advanceUntilIdle()
        assertEquals("tok-y", h.bodies().last().getString("purchase_token"))
    }
}
