package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

class ParityTest {
    private val activity = Activity()
    private val saved = Locale.getDefault()
    private val target = productTarget("96c3872f-573d-4864-8dd0-6c676d88c1d7")
    private val checkout = PaymentMethod("checkout", "Pay online", listOf(PaymentField("email", true)), "redirect")
    private val googlePay = PaymentMethod("google_pay", "Google Pay", emptyList(), "wallet")
    private val paymentId = "4ec953c1-887c-5859-9877-a4d023f920e3"
    private val intentRoute = "GET payment_intents/pi_3Abc?client_secret=pi_3Abc_secret_xyz"
    private val confirmRoute = "POST payment_intents/pi_3Abc/confirm"

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun usLocale() = Locale.setDefault(Locale.US)

    @After
    fun restoreLocale() = Locale.setDefault(saved)

    private suspend fun loggedIn(h: Harness): Harness {
        h.transport.on("POST client/login", 200, fixture("customer_anonymous.json"))
        h.core.logIn("tok-1")
        h.transport.on("GET client/customer", 200, fixture("customer_pro.json"))
        return h
    }

    private fun walletHarness(h: Harness): Harness {
        h.transport.on("POST client/payments", 201, fixture("payment_wallet.json"))
        h.wallet.paymentData = """{"paymentMethodData":{"tokenizationData":{"token":"{\"id\":\"tok_123\"}"}}}"""
        h.transport.on("POST payment_methods", 200, """{"id":"pm_1"}""")
        h.transport.on("GET client/payments/$paymentId", 200, fixture("payment_status_success.json"))
        return h
    }

    private fun Harness.keys() = transport.requestsTo("POST client/payments").map { it.headers["Idempotency-Key"] }

    @Test
    fun anotherBaseUrlOrLogLevelRebuildsAndIdenticalOptionsDoNot() = runTest {
        val configuration = Configuration(MutableSharedFlow(replay = 1))
        var created = 0
        val cores = List(4) { Harness(eagerScope()) }
        fun configure(url: String?, level: LogLevel) = configuration.configure("pk_test_a", {}, url, level) { cores[created++].core }
        configure(null, LogLevel.OFF)
        configure(null, LogLevel.OFF)
        assertEquals(1, created)
        configure("http://10.0.2.2:8080", LogLevel.OFF)
        assertEquals(2, created)
        assertTrue(cores[0].billing.stopped)
        configure("http://10.0.2.2:8080", LogLevel.DEBUG)
        assertEquals(3, created)
        configure("http://10.0.2.2:8080", LogLevel.DEBUG)
        assertEquals(3, created)
    }

    @Test
    fun testStorePricesUseTheLocaleCurrencyFormatWithTheCurrencysDigits() {
        assertEquals("$9.99", testStorePrice(9.99, "USD", Locale.US))
        assertEquals("¥500", testStorePrice(500.0, "JPY", Locale.US))
        assertEquals("1.234", testStorePrice(1.234, "KWD", Locale.US).filter { it.isDigit() || it == '.' })
        assertTrue(testStorePrice(9.99, "EUR", Locale.GERMANY).contains("9,99"))
        assertEquals("ZZZ 9.99", testStorePrice(9.99, "ZZZ", Locale.US))
    }

    @Test
    fun retryAfterIsWholeSecondsRoundedUpAndHonoursTheHttpDate() {
        val now = 1_445_412_480_000L
        assertEquals(2L, parseRetryAfter("1.2", now))
        assertEquals(7L, parseRetryAfter(" 7 ", now))
        assertEquals(0L, parseRetryAfter("0", now))
        assertEquals(10L, parseRetryAfter("Wed, 21 Oct 2015 07:28:10 GMT", now))
        assertNull(parseRetryAfter("Wed, 21 Oct 2015 07:27:00 GMT", now))
        listOf("-1", "NaN", "Infinity", "1e999", "5d", "soon", "").forEach { assertNull(it, parseRetryAfter(it, now)) }
        assertNull(parseRetryAfter(null, now))
    }

    private suspend fun assertBusy(block: suspend () -> Unit) {
        try {
            block()
            fail("expected PRESENTATION_IN_PROGRESS")
        } catch (e: ApiError) {
            assertEquals("PRESENTATION_IN_PROGRESS", e.code)
            assertEquals(0, e.httpStatus)
        }
    }

    @Test
    fun everySheetPathFailsClearlyWhenTheActivityIsFinishing() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope(), key = "pk_test_abc")))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.billing.available = playCatalog()
        val pkg = h.core.offerings().current!!.packages.first { it.identifier == "web_only" }
        val gone = object : Activity() {
            override fun isFinishing() = true
        }
        suspend fun assertUnavailable(block: suspend () -> Unit) {
            try {
                block()
                fail("expected PRESENTATION_UNAVAILABLE")
            } catch (e: ApiError) {
                assertEquals("PRESENTATION_UNAVAILABLE", e.code)
            }
        }
        assertUnavailable { h.core.presentPaywall(gone, null) }
        assertUnavailable { h.core.pay.pay(gone, target, checkout, PaymentDetails()) }
        assertUnavailable { h.core.pay.pay(gone, target, googlePay, PaymentDetails()) }
        assertUnavailable { h.core.purchase(gone, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }
        assertTrue(h.transport.requestsTo("POST client/payments").isEmpty())
        assertTrue(h.page.opened.isEmpty() && h.wallet.requests.isEmpty() && h.testStore.asked.isEmpty())
    }

    @Test
    fun onlyOneSheetAtATimeWhateverTheFirstOneIs() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope(), key = "pk_test_abc")))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.billing.available = playCatalog()
        val pkg = h.core.offerings().current!!.packages.first { it.identifier == "web_only" }
        assertTrue(pkg.isTestStore)

        val paywall = async(start = CoroutineStart.UNDISPATCHED) { h.core.presentPaywall(activity, null) }
        assertBusy { h.core.presentPaywall(activity, null) }
        assertBusy { h.core.pay.pay(activity, target, checkout, PaymentDetails()) }
        assertBusy { h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.paywall.model.dismiss()
        paywall.await()

        h.testStore.gate = CompletableDeferred()
        val purchase = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }
        assertBusy { h.core.presentPaywall(activity, null) }
        h.testStore.gate!!.complete(Unit)
        purchase.await()

        h.transport.on("POST client/payments", 201, fixture("payment_wallet.json"))
        h.transport.on(intentRoute, 200, """{"status":"requires_payment_method"}""")
        h.wallet.gate = CompletableDeferred()
        val wallet = async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.pay.pay(activity, target, googlePay, PaymentDetails()) } }
        assertBusy { h.core.presentPaywall(activity, null) }
        h.wallet.gate!!.complete(Unit)
        wallet.await()
        val last = async(start = CoroutineStart.UNDISPATCHED) { h.core.presentPaywall(activity, null) }
        h.paywall.model.dismiss()
        last.await()
    }

    @Test
    fun startRetriesAnyServerErrorAnd408And429WithTheSameKeyHonouringRetryAfter() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 500, """{"success":false,"error":{"code":"X","message":"x"}}""", retryAfter = 3)
        h.transport.then("POST client/payments", 408, "")
        h.transport.then("POST client/payments", 429, "", retryAfter = 99)
        h.transport.then("POST client/payments", 201, fixture("payment_redirect.json"))
        h.transport.on("GET client/payments/$paymentId", 200, fixture("payment_status_success.json"))
        h.page.session.returned.complete(Unit)
        val started = testScheduler.currentTime
        assertTrue(h.core.pay.pay(activity, target, checkout, PaymentDetails()) is PaymentResult.Success)
        assertEquals(1, h.keys().toSet().size)
        assertEquals(4, h.keys().size)
        assertEquals(3_000L + 1_000L + 30_000L, testScheduler.currentTime - started)
    }

    @Test
    fun theKeySurvivesExhaustedRetriesAndIsClearedByADefinitiveRefusalOrAnIdentityChange() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 502, "")
        repeat(2) { runCatching { h.core.pay.pay(activity, target, checkout, PaymentDetails()) } }
        assertEquals(1, h.keys().toSet().size)
        assertEquals(10, h.keys().size)

        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        h.core.logIn("tok-2")
        h.transport.on("POST client/payments", 400, """{"success":false,"error":{"code":"BAD","message":"no"}}""")
        runCatching { h.core.pay.pay(activity, target, checkout, PaymentDetails()) }
        assertEquals(2, h.keys().toSet().size)
        runCatching { h.core.pay.pay(activity, target, checkout, PaymentDetails()) }
        assertEquals(3, h.keys().toSet().size)

        h.transport.on("POST client/payments", 502, "")
        runCatching { h.core.pay.pay(activity, target, checkout, PaymentDetails()) }
        h.core.logOut()
        h.core.logIn("tok-3")
        runCatching { h.core.pay.pay(activity, target, checkout, PaymentDetails()) }
        assertEquals(5, h.keys().toSet().size)
    }

    @Test
    fun anAlreadyConfirmedIntentIsNeitherTokenisedNorConfirmed() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())))
        h.transport.on(intentRoute, 200, """{"status":"succeeded"}""")
        assertTrue(h.core.pay.pay(activity, target, googlePay, PaymentDetails()) is PaymentResult.Success)
        assertTrue(h.wallet.requests.isEmpty())
        assertTrue(h.transport.requestsTo(confirmRoute).isEmpty())
    }

    @Test
    fun aFailedConfirmIsResolvedByReadingTheIntent() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())))
        h.transport.on(intentRoute, 200, """{"status":"requires_payment_method"}""")
        h.transport.then(intentRoute, 200, """{"status":"processing"}""")
        h.transport.on(confirmRoute, 500, """{"error":{"code":"api_error"}}""")
        assertTrue(h.core.pay.pay(activity, target, googlePay, PaymentDetails()) is PaymentResult.Success)
        assertEquals(1, h.transport.requestsTo(confirmRoute).size)
    }

    private val mismatch = """{"success":false,"error":{"code":"ACCOUNT_TOKEN_MISMATCH","message":"other customer"}}"""

    private suspend fun Harness.refusedPurchase(body: String, status: Int) {
        billing.available = playCatalog()
        val pkg = core.offerings().current!!.packages.first { it.identifier == "monthly" }
        billing.owned = listOf(purchase("tok-x", "pro"))
        billing.outcome = PurchaseUpdate(BillingResponseCode.OK, billing.owned)
        transport.on("POST client/purchases", status, body)
        transport.on("POST client/login", 200, fixture("customer_pro.json"))
        runCatching { core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION) }
    }

    @Test
    fun anIdentityBoundRefusalIsNotRetriedInTheSessionButSentAgainAfterLogInAndLogOut() = runTest {
        val h = Harness(eagerScope())
        h.refusedPurchase(mismatch, 409)
        advanceTimeBy(3_600_000)
        assertEquals(1, h.transport.requestsTo("POST client/purchases").size)
        h.transport.on("POST client/purchases", 200, fixture("customer_pro.json"))
        h.core.logIn("tok-1")
        advanceUntilIdle()
        assertEquals(2, h.transport.requestsTo("POST client/purchases").size)
        h.core.logOut()
        advanceUntilIdle()
        assertEquals(2, h.transport.requestsTo("POST client/purchases").size)
    }

    @Test
    fun anIdentityBoundRefusalIsSentAgainAtTheNextLaunchAndOtherRefusalsNeverAfterSignIn() = runTest {
        val h = Harness(eagerScope())
        h.refusedPurchase("""{"success":false,"error":{"code":"STORE_NOT_CONFIGURED","message":"no"}}""", 400)
        h.core.logIn("tok-1")
        advanceUntilIdle()
        assertEquals(1, h.transport.requestsTo("POST client/purchases").size)
        h.transport.on("POST client/purchases", 409, mismatch)
        h.core.resync()
        advanceUntilIdle()
        assertEquals(2, h.transport.requestsTo("POST client/purchases").size)
    }

    @Test
    fun aFailedLogInAfterLogOutDoesNotRestoreTheOldToken() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        h.core.logIn("old")
        h.transport.on("POST client/login", 500, "")
        h.transport.gate = CompletableDeferred()
        val second = async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.logIn("new") } }
        h.core.logOut()
        h.transport.gate!!.complete(Unit)
        second.await()
        assertNull(h.store.get("customer_token"))
        try {
            h.core.pay.paymentMethods(null, null)
            fail()
        } catch (e: LoginRequiredError) {
        }
    }

    @Test
    fun aLogInResponseArrivingAfterLogOutDoesNotSignIn() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        h.transport.gate = CompletableDeferred()
        val login = async(start = CoroutineStart.UNDISPATCHED) { h.core.logIn("tok") }
        h.core.logOut()
        h.transport.gate!!.complete(Unit)
        login.await()
        assertNull(h.store.get("customer_token"))
        try {
            h.core.pay.paymentMethods(null, null)
            fail()
        } catch (e: LoginRequiredError) {
        }
    }

    @Test
    fun anOfferingsLoadInFlightAcrossLogInIsNotCachedAndLogInClearsTheCache() = runTest {
        val h = Harness(eagerScope())
        h.core.offerings()
        h.transport.on("POST client/login", 200, fixture("customer_pro.json"))
        h.core.logIn("tok")
        h.core.packageFor("default", "monthly")
        assertEquals(2, h.transport.requestsTo("GET client/offerings").size)
        h.transport.gate = CompletableDeferred()
        val inFlight = async(start = CoroutineStart.UNDISPATCHED) { h.core.offerings() }
        h.core.logOut()
        h.transport.gate!!.complete(Unit)
        inFlight.await()
        h.transport.gate = null
        h.core.packageFor("default", "monthly")
        assertEquals(4, h.transport.requestsTo("GET client/offerings").size)
    }

    @Test
    fun aFailedProductQueryDoesNotTurnPackagesIntoTestStorePackages() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.billing.queryFailureCode = BillingResponseCode.ERROR
        val packages = h.core.offerings().current!!.packages
        assertTrue(packages.none { it.isAvailable || it.isTestStore })
        assertTrue(h.transport.requestsTo("POST client/store_products").isEmpty())
    }

    @Test
    fun theLatestTimeSeenOfflineIsNeverGoneBackFrom() = runTest {
        val h = Harness(eagerScope())
        val data = JSONObject(fixture("customer_pro.json")).getJSONObject("data")
        val pro = data.getJSONObject("entitlements").getJSONObject("active").getJSONObject("pro")
        pro.put("expiration_date", "2030-01-01T00:00:00Z")
        data.getJSONObject("entitlements").put("all", JSONObject().put("pro", pro))
        h.store.put("customer_info", data.toString())
        h.transport.offline = true
        val expiry = 1_893_456_000_000L
        h.core.now = { expiry + 3_600_000 }
        assertFalse(h.core.isEntitled("pro"))
        h.core.now = { expiry - 3_600_000 }
        assertFalse(h.core.isEntitled("pro"))
    }

    @Test
    fun aRemovedValueIsNotBroughtBackFromTheBackupCopy() {
        val file = File(folder.root, "store.json")
        FileStore(file).apply {
            put("anonymous_id", "a1")
            put("customer_token", "t1")
            put("customer_token", null)
        }
        file.writeText("{corrupt")
        val recovered = FileStore(file)
        assertEquals("a1", recovered.get("anonymous_id"))
        assertNull(recovered.get("customer_token"))
    }
}
