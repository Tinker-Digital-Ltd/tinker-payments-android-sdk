package co.ke.tinker.payments.android

import android.app.Activity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PaymentsTest {
    private val activity = Activity()
    private val paymentId = "4ec953c1-887c-5859-9877-a4d023f920e3"
    private val checkout = PaymentMethod("checkout", "Pay online", listOf(PaymentField("email", true)), "redirect")
    private val mobileMoney = PaymentMethod("mobile_money", "Mobile money", listOf(PaymentField("phone", true)), "await_customer")
    private val target = productTarget("96c3872f-573d-4864-8dd0-6c676d88c1d7")
    private val statusRoute = "GET client/payments/$paymentId"

    private suspend fun loggedIn(h: Harness): Harness {
        h.transport.on("POST client/login", 200, fixture("customer_anonymous.json"))
        h.core.logIn("tok-1")
        h.transport.on("GET client/customer", 200, fixture("customer_anonymous.json"))
        h.transport.then("GET client/customer", 200, fixture("customer_pro.json"))
        return h
    }

    private fun Harness.statuses(vararg bodies: String) {
        transport.on(statusRoute, 200, bodies.first())
        bodies.drop(1).forEach { transport.then(statusRoute, 200, it) }
    }

    private val pending get() = fixture("payment_status_pending.json")
    private val success get() = fixture("payment_status_success.json")

    @Test
    fun walletMethodsAreLeftOutAndRequestsCarryTheQuery() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("GET client/payment_methods?currency=USD&country=KE", 200, fixture("payment_methods_usd.json"))
        val methods = h.core.pay.paymentMethods("USD", "KE")
        assertEquals(listOf("checkout", "bnpl"), methods.map { it.method })
        assertEquals(listOf(PaymentField("email", true)), methods.first().fields)
        assertEquals("Bearer tok-1", h.transport.requests.last().headers["Authorization"])
    }

    @Test
    fun anonymousCustomersNeedToLogIn() = runTest {
        val h = Harness(eagerScope())
        for (call in listOf<suspend () -> Any>(
            { h.core.pay.paymentMethods("USD", null) },
            { h.core.pay.pay(activity, target, checkout, PaymentDetails()) },
            { h.core.pay.cancelSubscription("sub") },
        )) {
            try {
                call()
                fail()
            } catch (e: LoginRequiredError) {
                assertTrue(e.message!!.contains("logIn"))
            }
        }
        assertTrue(h.transport.requests.isEmpty())
    }

    @Test
    fun walletMethodsAreRefused() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        try {
            h.core.pay.pay(activity, target, PaymentMethod("apple_pay", "Apple Pay", emptyList(), "wallet"), PaymentDetails())
            fail()
        } catch (e: WalletNotSupportedError) {
            assertEquals("apple_pay", e.method)
        }
        assertTrue(h.transport.requestsTo("POST client/payments").isEmpty())
    }

    @Test
    fun redirectPaymentOpensThePageAndReturnsSuccessWhenPaid() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(pending, pending, success)

        val result = h.core.pay.pay(activity, target, checkout, PaymentDetails(email = "ada@example.test"))

        assertEquals("pro", (result as PaymentResult.Success).customerInfo.entitlements.active.keys.single())
        assertEquals(listOf("https://checkout.example.test/session/2"), h.page.opened)
        assertEquals(1, h.page.session.finished)
        val request = h.transport.requestsTo("POST client/payments").single()
        val body = h.transport.bodyOf("POST client/payments")
        assertEquals("96c3872f-573d-4864-8dd0-6c676d88c1d7", body.getString("product_id"))
        assertEquals("checkout", body.getString("method"))
        assertEquals("ada@example.test", body.getString("email"))
        assertFalse(body.has("return_url"))
        assertTrue(request.headers.getValue("Idempotency-Key").isNotEmpty())
        assertEquals(3, h.transport.requestsTo(statusRoute).size)
        assertEquals("pro", h.core.customerInfoUpdates.replayCache.last().entitlements.active.keys.single())
    }

    @Test
    fun packagesAreSentAsOfferingAndPackage() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.billing.available = playCatalog()
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(success)
        val pkg = h.core.offerings().current!!.packages.first { it.identifier == "coins" }
        h.core.pay.pay(activity, packageTarget(pkg), checkout, PaymentDetails())
        val body = h.transport.bodyOf("POST client/payments")
        assertEquals("default", body.getString("offering"))
        assertEquals("coins", body.getString("package"))
        assertFalse(body.has("product_id"))
    }

    @Test
    fun customerReturningEarlyWithAnUnfinishedPaymentIsCancelled() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(pending)
        h.page.session.returned.complete(Unit)

        assertEquals(PaymentResult.Cancelled, h.core.pay.pay(activity, target, checkout, PaymentDetails()))
        assertEquals(1, h.page.session.finished)
    }

    @Test
    fun customerReturningAfterTheyPaidGetsTheFinalResult() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(pending, success)
        h.page.session.returned.complete(Unit)

        assertTrue(h.core.pay.pay(activity, target, checkout, PaymentDetails()) is PaymentResult.Success)
    }

    @Test
    fun mobileMoneyWaitsForThePrompt() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_await.json"))
        h.transport.on("GET client/payments/0a0dac4d-4fdb-4bdb-8d44-bcd95cfb61e0", 200, pending)
        h.transport.then("GET client/payments/0a0dac4d-4fdb-4bdb-8d44-bcd95cfb61e0", 200, success)

        val result = h.core.pay.pay(activity, target, mobileMoney, PaymentDetails(phone = "254712345678"))

        assertTrue(result is PaymentResult.Success)
        assertTrue(h.page.opened.isEmpty())
        assertEquals("254712345678", h.transport.bodyOf("POST client/payments").getString("phone"))
    }

    @Test
    fun mobileMoneyTimesOutAsPending() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_await.json"))
        h.transport.on("GET client/payments/0a0dac4d-4fdb-4bdb-8d44-bcd95cfb61e0", 200, pending)

        val result = h.core.pay.pay(activity, target, mobileMoney, PaymentDetails())

        assertEquals(PaymentResult.Pending("0a0dac4d-4fdb-4bdb-8d44-bcd95cfb61e0"), result)
        assertTrue(testScheduler.currentTime in 120_000L..125_000L)
    }

    @Test
    fun failedPaymentsReturnTheStatus() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(fixture("payment_status_failed.json"))
        assertEquals(PaymentResult.Failed("failed"), h.core.pay.pay(activity, target, checkout, PaymentDetails()))
    }

    @Test
    fun theSameIdempotencyKeyIsReusedAfterANetworkErrorAnd202() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", -1, "")
        h.transport.then("POST client/payments", 202, fixture("payment_accepted.json"))
        h.transport.then("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(success)

        assertTrue(h.core.pay.pay(activity, target, checkout, PaymentDetails()) is PaymentResult.Success)

        val posts = h.transport.requestsTo("POST client/payments")
        assertEquals(3, posts.size)
        assertEquals(1, posts.map { it.headers["Idempotency-Key"] }.toSet().size)
        assertEquals(1, posts.map { it.body }.toSet().size)
    }

    @Test
    fun aNewPayCallUsesANewKey() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(success)
        h.core.pay.pay(activity, target, checkout, PaymentDetails())
        h.core.pay.pay(activity, target, checkout, PaymentDetails())
        assertEquals(2, h.transport.requestsTo("POST client/payments").map { it.headers["Idempotency-Key"] }.toSet().size)
    }

    @Test
    fun aPaymentThatNeverStartsKeepsReportingAnApiError() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 202, fixture("payment_accepted.json"))
        try {
            h.core.pay.pay(activity, target, checkout, PaymentDetails())
            fail()
        } catch (e: ApiError) {
            assertEquals("PAYMENT_STILL_STARTING", e.code)
        }
        assertEquals(5, h.transport.requestsTo("POST client/payments").size)
    }

    @Test
    fun useStoreBillingExplainsWhatToDo() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 409, fixture("error_use_store_billing.json"))
        try {
            h.core.pay.pay(activity, target, checkout, PaymentDetails())
            fail()
        } catch (e: UseStoreBillingError) {
            assertTrue(e.message!!.contains("Tinker.purchase"))
            assertTrue(e.message!!.contains("Purchase rules"))
        }
        assertEquals(1, h.transport.requestsTo("POST client/payments").size)
    }

    @Test
    fun subscriptionsAreFollowedThroughCustomerInfo() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_subscription.json"))
        h.transport.on("GET client/customer", 200, fixture("customer_anonymous.json"))
        h.transport.then("GET client/customer", 200, fixture("customer_anonymous.json"))
        h.transport.then("GET client/customer", 200, fixture("customer_pro.json"))

        val result = h.core.pay.pay(activity, target, checkout, PaymentDetails())

        assertEquals("user_42", (result as PaymentResult.Success).customerInfo.externalCustomerId)
        assertTrue(h.transport.requests.none { it.url.contains("client/payments/") })
    }

    @Test
    fun aPaymentWithNoNextActionIsReadOnce() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_subscription.json").replace("\"subscription\"", "\"payment\"").replace("50a26ef2-07f1-474b-8d00-7a5eec861d83", paymentId))
        h.statuses(pending)
        assertEquals(PaymentResult.Pending(paymentId), h.core.pay.pay(activity, target, checkout, PaymentDetails()))
        assertEquals(1, h.transport.requestsTo(statusRoute).size)
    }

    @Test
    fun cancelSubscriptionPostsAndRefreshesTheCustomer() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/subscriptions/50a26ef2/cancel", 200, fixture("cancel_ok.json"))
        val info = h.core.pay.cancelSubscription("50a26ef2")
        assertEquals(1, h.transport.requestsTo("POST client/subscriptions/50a26ef2/cancel").size)
        assertEquals("Bearer tok-1", h.transport.requests.first { it.url.endsWith("/cancel") }.headers["Authorization"])
        assertEquals("6f1c1c3e-0f4b-4d8a-9a3e-2b7f6c0d9a11", info.appAccountToken)
    }

    @Test
    fun storeBilledSubscriptionsAreAnApiErrorPointingToStoreManagement() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/subscriptions/sub-1/cancel", 409, fixture("error_store_billed.json"))
        try {
            h.core.pay.cancelSubscription("sub-1")
            fail()
        } catch (e: ApiError) {
            assertEquals("STORE_BILLED_SUBSCRIPTION", e.code)
        }
    }

    @Test
    fun manageSubscriptionsLinksToPlay() = runTest {
        val h = Harness(eagerScope())
        h.billing.available = playCatalog()
        val monthly = h.core.offerings().current!!.packages.first { it.identifier == "monthly" }
        val coins = h.core.offerings().current!!.packages.first { it.identifier == "coins" }
        assertEquals("https://play.google.com/store/account/subscriptions?package=com.app&sku=pro", manageSubscriptionsUrl(monthly, "com.app"))
        assertEquals("https://play.google.com/store/account/subscriptions?package=com.app", manageSubscriptionsUrl(coins, "com.app"))
    }
}
