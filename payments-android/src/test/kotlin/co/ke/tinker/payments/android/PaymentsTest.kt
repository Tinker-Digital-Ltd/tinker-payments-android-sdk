package co.ke.tinker.payments.android

import android.app.Activity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.json.JSONObject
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
        h.transport.on("GET client/customer", 200, fixture("customer_pro.json"))
        return h
    }

    private fun Harness.statuses(vararg bodies: String) {
        transport.on(statusRoute, 200, bodies.first())
        bodies.drop(1).forEach { transport.then(statusRoute, 200, it) }
    }

    private val pending get() = fixture("payment_status_pending.json")
    private val success get() = fixture("payment_status_success.json")
    private fun withStatus(status: String) = pending.replace("\"pending\"", "\"$status\"")

    @Test
    fun walletMethodsAreLeftOutAndRequestsCarryTheQuery() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.wallet.ready = false
        h.transport.on("GET client/payment_methods?currency=USD&country=KE", 200, fixture("payment_methods_usd.json"))
        val methods = h.core.pay.paymentMethods("USD", "KE")
        assertEquals(listOf("checkout", "bnpl"), methods.map { it.method })
        assertEquals(listOf(PaymentField("email", true)), methods.first().fields)
        assertEquals("Bearer tok-1", h.transport.requests.last().headers["Authorization"])
    }

    @Test
    fun queryValuesArePercentEncoded() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("GET client/payment_methods?currency=K%26S&country=K%20E", 200, fixture("payment_methods_kes.json"))
        assertEquals("mobile_money", h.core.pay.paymentMethods("K&S", "K E").single().method)
    }

    @Test
    fun pollingKeepsGoingThroughRateLimitsAndServerErrors() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.transport.on(statusRoute, 429, """{"success":false,"error":{"code":"RATE_LIMIT_EXCEEDED","message":"slow down"}}""", retryAfter = 3)
        h.transport.then(statusRoute, 503, "")
        h.transport.then(statusRoute, 200, success)
        assertTrue(h.core.pay.pay(activity, target, checkout, PaymentDetails()) is PaymentResult.Success)
        assertEquals(3, h.transport.requestsTo(statusRoute).size)
    }

    @Test
    fun pollingStillFailsOnOtherClientErrors() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.transport.on(statusRoute, 404, """{"success":false,"error":{"code":"PAYMENT_NOT_FOUND","message":"gone"}}""")
        try {
            h.core.pay.pay(activity, target, checkout, PaymentDetails())
            fail()
        } catch (e: ApiError) {
            assertEquals("PAYMENT_NOT_FOUND", e.code)
        }
    }

    @Test
    fun startRetriesA503WithTheSameKeyButNotOtherErrors() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 503, """{"success":false,"error":{"code":"INITIATION_UNAVAILABLE","message":"later"}}""", retryAfter = 2)
        h.transport.then("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(success)
        assertTrue(h.core.pay.pay(activity, target, checkout, PaymentDetails()) is PaymentResult.Success)
        assertEquals(1, h.transport.requestsTo("POST client/payments").map { it.headers["Idempotency-Key"] }.toSet().size)

        h.transport.on("POST client/payments", 502, """{"success":false,"error":{"code":"X","message":"bad gateway"}}""")
        try {
            h.core.pay.pay(activity, target, checkout, PaymentDetails())
            fail()
        } catch (e: ApiError) {
            assertEquals(502, e.httpStatus)
        }
    }

    @Test
    fun googlePayIsListedOnlyWhenTheDeviceIsReady() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("GET client/payment_methods", 200, fixture("payment_methods_usd.json"))
        assertEquals(listOf("checkout", "google_pay", "bnpl"), h.core.pay.paymentMethods(null, null).map { it.method })
        h.wallet.readyFails = true
        assertEquals(listOf("checkout", "bnpl"), h.core.pay.paymentMethods(null, null).map { it.method })
    }

    @Test
    fun currencyAndCountryAreOptional() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("GET client/payment_methods", 200, fixture("payment_methods_kes.json"))
        h.transport.on("GET client/payment_methods?country=KE", 200, fixture("payment_methods_kes.json"))
        assertEquals("mobile_money", h.core.pay.paymentMethods(null, null).single().method)
        assertEquals("mobile_money", h.core.pay.paymentMethods(null, "KE").single().method)
    }

    @Test
    fun presentPaywallOpensTheHostedPaywallAndReturnsFreshInfo() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.page.session.returned.complete(Unit)
        val info = h.core.presentPaywall(activity, "default offer", "https://app.example.com/back?a=1")
        assertEquals("user_42", info.externalCustomerId)
        assertEquals(
            "https://tinkerpayments.com/paywall?pk=pk_live_abc&return_url=https%3A%2F%2Fapp.example.com%2Fback%3Fa%3D1&offering=default%20offer#token=tok-1",
            h.page.opened.single(),
        )
        assertEquals(1, h.page.session.finished)
    }

    @Test
    fun presentPaywallReturnsToTinkersPageByDefault() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.page.session.returned.complete(Unit)
        h.core.presentPaywall(activity, null, null)
        assertEquals("https://tinkerpayments.com/paywall?pk=pk_live_abc&return_url=https%3A%2F%2Ftinkerpayments.com%2Fpay%2Freturn#token=tok-1", h.page.opened.single())
    }

    @Test
    fun presentPaywallEncodesTheTokenInTheFragmentOnly() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/login", 200, fixture("customer_anonymous.json"))
        h.core.logIn("a+b/c=d.e&f")
        h.transport.on("GET client/customer", 200, fixture("customer_pro.json"))
        h.page.session.returned.complete(Unit)
        h.core.presentPaywall(activity, null, null)
        val url = h.page.opened.single()
        assertEquals("token=a%2Bb%2Fc%3Dd.e%26f", url.substringAfter('#'))
        assertFalse(url.substringBefore('#').contains("token"))
    }

    @Test
    fun presentPaywallOpensTheConfiguredSiteAndReturnsThere() = runTest {
        val h = loggedIn(Harness(eagerScope(), paywallBaseUrl = "http://10.0.2.2:3000/"))
        h.page.session.returned.complete(Unit)
        h.core.presentPaywall(activity, null, null)
        assertEquals("http://10.0.2.2:3000/paywall?pk=pk_live_abc&return_url=http%3A%2F%2F10.0.2.2%3A3000%2Fpay%2Freturn#token=tok-1", h.page.opened.single())
    }

    @Test
    fun presentPaywallNeverLogsTheTokenOrTheUrl() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.page.session.returned.complete(Unit)
        h.core.presentPaywall(activity, "default", null)
        assertFalse((h.logs + h.errors).any { "tok-1" in it || "paywall" in it })
    }

    @Test
    fun presentPaywallNeedsALoggedInCustomer() = runTest {
        val h = Harness(eagerScope())
        try {
            h.core.presentPaywall(activity, null, null)
            fail()
        } catch (e: LoginRequiredError) {
            assertTrue(h.page.opened.isEmpty())
        }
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
    fun applePayIsRefusedOnAndroid() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        try {
            h.core.pay.pay(activity, target, PaymentMethod("apple_pay", "Apple Pay", emptyList(), "wallet"), PaymentDetails())
            fail()
        } catch (e: WalletNotSupportedError) {
            assertEquals("apple_pay", e.method)
        }
        assertTrue(h.transport.requestsTo("POST client/payments").isEmpty())
    }

    private val googlePay = PaymentMethod("google_pay", "Google Pay", emptyList(), "wallet")
    private val confirmRoute = "POST payment_intents/pi_3Abc/confirm"
    private val paymentData = """{"paymentMethodData":{"tokenizationData":{"token":"{\"id\":\"tok_123\",\"object\":\"token\"}"}}}"""

    private val methodRoute = "POST payment_methods"

    private fun walletHarness(h: Harness, confirm: String? = """{"status":"succeeded"}""", status: Int = 200): Harness {
        h.transport.on("POST client/payments", 201, fixture("payment_wallet.json"))
        h.wallet.paymentData = paymentData
        h.transport.on(methodRoute, 200, """{"id":"pm_1"}""")
        h.transport.on("GET payment_intents/pi_3Abc?client_secret=pi_3Abc_secret_xyz", 200, """{"status":"requires_payment_method"}""")
        confirm?.let { h.transport.on(confirmRoute, status, it) }
        return h
    }

    @Test
    fun googlePayConfirmsTheTokenWithStripeAndReturnsSuccessWhenPaid() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())))
        h.statuses(pending, success)

        val result = h.core.pay.pay(activity, target, googlePay, PaymentDetails())

        assertEquals("pro", (result as PaymentResult.Success).customerInfo.entitlements.active.keys.single())
        assertEquals("google_pay", h.transport.bodyOf("POST client/payments").getString("method"))
        val request = JSONObject(h.wallet.requests.single())
        val transaction = request.getJSONObject("transactionInfo")
        assertEquals("25.00", transaction.getString("totalPrice"))
        assertEquals("USD", transaction.getString("currencyCode"))
        assertEquals("US", transaction.getString("countryCode"))
        assertEquals("Acme", request.getJSONObject("merchantInfo").getString("merchantName"))
        val gateway = request.getJSONArray("allowedPaymentMethods").getJSONObject(0)
            .getJSONObject("tokenizationSpecification").getJSONObject("parameters")
        assertEquals("stripe", gateway.getString("gateway"))
        assertEquals("pk_test_abc123", gateway.getString("stripe:publishableKey"))
        assertEquals(listOf(true), h.wallet.environments)
        val stripe = h.transport.requestsTo(confirmRoute).single()
        assertEquals("Bearer pk_test_abc123", stripe.headers["Authorization"])
        assertEquals("https://api.stripe.com/v1/payment_intents/pi_3Abc/confirm", stripe.url)
        val form = stripe.body!!.split("&")
        assertTrue("client_secret=pi_3Abc_secret_xyz" in form)
        assertTrue("payment_method=pm_1" in form)
        assertTrue("return_url=https%3A%2F%2Fapp.example.test%2Fpay%2Freturn%3Fpayment%3D4ec953c1%26a%3Db%2Bc" in form)
        assertFalse(form.any { it.startsWith("payment_method_data") })
        val method = h.transport.requestsTo(methodRoute).single()
        assertEquals("Bearer pk_test_abc123", method.headers["Authorization"])
        assertEquals(listOf("type=card", "card[token]=tok_123"), method.body!!.split("&"))
        assertTrue(h.page.opened.isEmpty())
    }

    @Test
    fun googlePayFallsBackToTheDeviceCountryAndTheAppName() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())))
        val body = JSONObject(fixture("payment_wallet.json"))
        body.getJSONObject("data").getJSONObject("next_action").remove("country")
        body.getJSONObject("data").getJSONObject("next_action").remove("merchant_name")
        body.getJSONObject("data").getJSONObject("next_action").remove("return_url")
        h.transport.on("POST client/payments", 201, body.toString())
        h.statuses(success)
        h.core.pay.pay(activity, target, googlePay, PaymentDetails())
        val request = JSONObject(h.wallet.requests.single())
        assertEquals("Sample App", request.getJSONObject("merchantInfo").getString("merchantName"))
        assertTrue(request.getJSONObject("transactionInfo").getString("countryCode").isNotEmpty())
        assertTrue(h.transport.requestsTo(confirmRoute).single().body!!.split("&").none { it.startsWith("return_url") })
    }

    @Test
    fun dismissingTheGooglePaySheetCancels() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())), confirm = null)
        h.wallet.paymentData = null
        assertEquals(PaymentResult.Cancelled, h.core.pay.pay(activity, target, googlePay, PaymentDetails()))
        assertTrue(h.transport.requestsTo(confirmRoute).isEmpty())
    }

    @Test
    fun aDeclinedConfirmationFails() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())), """{"error":{"code":"card_declined","message":"Declined"}}""", 402)
        assertEquals(PaymentResult.Failed("card_declined"), h.core.pay.pay(activity, target, googlePay, PaymentDetails()))
        assertTrue(h.transport.requestsTo(statusRoute).isEmpty())
    }

    @Test
    fun aRejectedTokenFailsWithoutConfirming() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())), confirm = null)
        h.transport.on(methodRoute, 402, """{"error":{"code":"invalid_token"}}""")
        assertEquals(PaymentResult.Failed("invalid_token"), h.core.pay.pay(activity, target, googlePay, PaymentDetails()))
        assertTrue(h.transport.requestsTo(confirmRoute).isEmpty())
    }

    @Test
    fun aSheetErrorFails() = runTest {
        val h = walletHarness(loggedIn(Harness(eagerScope())), confirm = null)
        h.wallet.failure = WalletFailure(10)
        assertEquals(PaymentResult.Failed("wallet_error"), h.core.pay.pay(activity, target, googlePay, PaymentDetails()))
    }

    @Test
    fun threeDSecureRedirectOpensThePageAndWaitsForSuccess() = runTest {
        val h = walletHarness(
            loggedIn(Harness(eagerScope())),
            """{"status":"requires_action","next_action":{"type":"redirect_to_url","redirect_to_url":{"url":"https://hooks.stripe.com/3d_secure/1"}}}""",
        )
        h.statuses(pending, success)
        h.page.session.returned.complete(Unit)

        val result = h.core.pay.pay(activity, target, googlePay, PaymentDetails())

        assertTrue(result is PaymentResult.Success)
        assertEquals(listOf("https://hooks.stripe.com/3d_secure/1"), h.page.opened)
        assertEquals(1, h.page.session.finished)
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
        assertEquals("pro", h.updates.replayCache.last().entitlements.active.keys.single())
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
    fun authorisedKeepsWaitingUntilSuccess() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(withStatus("authorised"), success)
        assertTrue(h.core.pay.pay(activity, target, checkout, PaymentDetails()) is PaymentResult.Success)
        assertEquals(2, h.transport.requestsTo(statusRoute).size)
    }

    @Test
    fun authorisedAndUnknownStatusesTimeOutAsPending() = runTest {
        for (status in listOf("authorised", "on_hold")) {
            val h = loggedIn(Harness(eagerScope()))
            h.transport.on("POST client/payments", 201, fixture("payment_await.json"))
            h.transport.on("GET client/payments/0a0dac4d-4fdb-4bdb-8d44-bcd95cfb61e0", 200, withStatus(status))
            assertEquals(PaymentResult.Pending("0a0dac4d-4fdb-4bdb-8d44-bcd95cfb61e0"), h.core.pay.pay(activity, target, mobileMoney, PaymentDetails()))
        }
    }

    @Test
    fun partiallyRefundedIsPaidAndTheOtherFinalStatusesAreFailures() = runTest {
        for (status in listOf("captured", "partially_refunded", "refunded", "reversed", "blocked", "expired", "cancelled")) {
            val h = loggedIn(Harness(eagerScope()))
            h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
            h.statuses(withStatus(status))
            val result = h.core.pay.pay(activity, target, checkout, PaymentDetails())
            if (status == "captured" || status == "partially_refunded") assertTrue(status, result is PaymentResult.Success) else assertEquals(PaymentResult.Failed(status), result)
        }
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

    private val subscriptionRoute = "GET client/subscriptions/50a26ef2-07f1-474b-8d00-7a5eec861d83"

    private fun Harness.subscriptionStatuses(vararg bodies: String) {
        transport.on(subscriptionRoute, 200, bodies.first())
        bodies.drop(1).forEach { transport.then(subscriptionRoute, 200, it) }
    }

    @Test
    fun subscriptionsArePolledOnTheirOwnRoute() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_subscription.json"))
        h.subscriptionStatuses(fixture("subscription_status_success.json"))

        val result = h.core.pay.pay(activity, target, checkout, PaymentDetails())

        assertEquals("user_42", (result as PaymentResult.Success).customerInfo.externalCustomerId)
        assertTrue(h.transport.requests.none { it.url.contains("client/payments/") })
        assertEquals(1, h.transport.requestsTo("GET client/customer").size)
    }

    @Test
    fun aSubscriptionWithARedirectOpensThePageAndWaitsForSuccess() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("subscription_redirect.json"))
        h.subscriptionStatuses(fixture("subscription_status_pending.json"), fixture("subscription_status_success.json"))
        assertTrue(h.core.pay.pay(activity, target, checkout, PaymentDetails()) is PaymentResult.Success)
        assertEquals(listOf("https://checkout.example.test/authorize/1"), h.page.opened)
    }

    @Test
    fun failedAndExpiredSubscriptionsAreFailures() = runTest {
        for (status in listOf("failed", "expired")) {
            val h = loggedIn(Harness(eagerScope()))
            h.transport.on("POST client/payments", 201, fixture("subscription_redirect.json"))
            h.subscriptionStatuses(fixture("subscription_status_$status.json"))
            assertEquals(PaymentResult.Failed(status), h.core.pay.pay(activity, target, checkout, PaymentDetails()))
        }
    }

    @Test
    fun aSubscriptionStillPendingAfterTenMinutesIsPendingWithItsId() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("subscription_redirect.json"))
        h.subscriptionStatuses(fixture("subscription_status_pending.json"))
        val result = h.core.pay.pay(activity, target, checkout, PaymentDetails())
        assertEquals(PaymentResult.Pending("50a26ef2-07f1-474b-8d00-7a5eec861d83"), result)
        assertTrue(testScheduler.currentTime in 600_000L..605_000L)
    }

    @Test
    fun buyingSomethingAlreadyOwnedReturnsAtOnce() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_subscription.json"))
        h.subscriptionStatuses(fixture("subscription_status_success.json"))
        h.core.pay.pay(activity, target, checkout, PaymentDetails())
        assertEquals(1, h.transport.requestsTo("GET client/customer").size)
        assertEquals(0, testScheduler.currentTime)
    }

    @Test
    fun successWaitsBrieflyUntilTheEntitlementIsActive() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        h.transport.on("POST client/payments", 201, fixture("payment_redirect.json"))
        h.statuses(success)
        h.transport.on("GET client/customer", 200, fixture("customer_anonymous.json"))
        h.transport.then("GET client/customer", 200, fixture("customer_pro.json"))
        val result = h.core.pay.pay(activity, target, checkout, PaymentDetails())
        assertEquals("pro", (result as PaymentResult.Success).customerInfo.entitlements.active.keys.single())
        assertEquals(2, h.transport.requestsTo("GET client/customer").size)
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
    fun cancelSubscriptionUsesTheResponseBodyInOneRequest() = runTest {
        val h = loggedIn(Harness(eagerScope()))
        val requestsBefore = h.transport.requests.size
        h.transport.on("POST client/subscriptions/50a26ef2/cancel", 200, fixture("cancel_customer.json"))
        val info = h.core.pay.cancelSubscription("50a26ef2")
        assertEquals(1, h.transport.requests.size - requestsBefore)
        assertEquals("Bearer tok-1", h.transport.requests.last().headers["Authorization"])
        assertEquals("user_1", info.externalCustomerId)
        assertEquals(false, info.entitlements.active.getValue("pro").willRenew)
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
