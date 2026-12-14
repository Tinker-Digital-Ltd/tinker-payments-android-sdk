package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Locale

class TinkerCoreTest {
    private val activity = Activity()
    private val saved = Locale.getDefault()

    @Before
    fun usLocale() = Locale.setDefault(Locale.US)

    @After
    fun restoreLocale() = Locale.setDefault(saved)


    private suspend fun Harness.package_(identifier: String): Package {
        billing.available = playCatalog()
        return core.offerings().current!!.packages.first { it.identifier == identifier }
    }

    @Test
    fun splitsCombinedProductIds() {
        assertEquals("member" to "monthly", splitPlayId("member:monthly"))
        assertEquals("member" to null, splitPlayId("member"))
        assertEquals("coins_100" to null, splitPlayId("coins_100"))
    }

    @Test
    fun picksTheBaseOfferOfTheBasePlan() {
        assertSame(monthlyOffer, pickOffer(listOf(promoOffer, monthlyOffer, annualOffer), "monthly"))
        assertSame(promoOffer, pickOffer(listOf(promoOffer, annualOffer), "monthly"))
        assertNull(pickOffer(listOf(monthlyOffer), "weekly"))
        assertSame(monthlyOffer, pickOffer(listOf(monthlyOffer), null))
    }

    @Test
    fun customerInfoIsCachedAndServedOffline() = runTest {
        val h = Harness(eagerScope())
        val online = h.core.customerInfo()
        h.transport.offline = true
        assertEquals(online, h.core.customerInfo())

        val restarted = TinkerCore("pk_test_abc", null, "0.1.0", h.transport, h.billing, h.page, h.wallet, h.testStore, h.store, eagerScope(), h.paywall) {}
        assertEquals(online, restarted.customerInfo())
    }

    @Test
    fun offlineWithoutCacheIsANetworkError() = runTest {
        val h = Harness(eagerScope())
        h.transport.offline = true
        try {
            h.core.customerInfo()
            fail()
        } catch (e: NetworkError) {
        }
    }

    @Test
    fun customerInfoUpdatesEmitsEachNewInfo() = runTest {
        val h = Harness(eagerScope())
        h.core.customerInfo()
        assertEquals("6f1c1c3e-0f4b-4d8a-9a3e-2b7f6c0d9a11", h.updates.first().appAccountToken)
    }

    @Test
    fun entitlementsAndAttributes() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("GET client/entitlements/pro", 200, fixture("entitlement_pro.json"))
        h.transport.on("POST client/attributes", 200, fixture("customer_pro.json"))
        assertFalse(h.core.entitlement("pro").isActive)
        assertFalse(h.core.isEntitled("pro"))
        h.core.setAttributes(mapOf("plan_hint" to "annual", "nickname" to null))
        val attributes = h.transport.bodyOf("POST client/attributes").getJSONObject("attributes")
        assertEquals("annual", attributes.getString("plan_hint"))
        assertTrue(attributes.isNull("nickname"))
    }

    @Test
    fun offeringsCarryPlayPricesAndFlagMissingProducts() = runTest {
        val h = Harness(eagerScope())
        val offerings = h.package_("monthly").let { h.core.offerings() }
        val packages = offerings.current!!.packages.associateBy { it.identifier }

        assertEquals("KES 50.00", packages.getValue("monthly").formattedPrice)
        assertEquals("token-monthly", packages.getValue("monthly").offerToken)
        assertEquals("KES 500.00", packages.getValue("annual").formattedPrice)
        assertEquals("KES 20.00", packages.getValue("coins").formattedPrice)
        assertTrue(packages.getValue("monthly").isAvailable)
        assertFalse(packages.getValue("web_only").isAvailable)
        assertEquals(listOf(listOf("pro"), listOf("coins_100")), h.billing.queriedIds.last().toList())
    }

    @Test
    fun aBasePlanPlayDoesNotKnowIsUnavailable() = runTest {
        val h = Harness(eagerScope())
        h.billing.available = mapOf("pro" to StoreProduct(null, listOf(monthlyOffer)), "coins_100" to playCatalog().getValue("coins_100"))
        val packages = h.core.offerings().current!!.packages.associateBy { it.identifier }
        assertTrue(packages.getValue("monthly").isAvailable)
        assertFalse(packages.getValue("annual").isAvailable)
    }

    @Test
    fun offeringsReportFoundAndMissingOncePerSet() = runTest {
        val h = Harness(eagerScope())
        h.billing.available = mapOf("pro" to StoreProduct(null, listOf(monthlyOffer)))
        h.core.offerings()
        h.core.offerings()
        advanceUntilIdle()

        val report = h.transport.bodyOf("POST client/store_products")
        assertEquals(1, h.transport.requestsTo("POST client/store_products").size)
        assertEquals("PLAY_STORE", report.getString("store"))
        assertEquals(listOf("pro:monthly"), report.getJSONArray("found").let { a -> List(a.length()) { a.getString(it) } })
        assertEquals(listOf("coins_100", "pro:annual"), report.getJSONArray("missing").let { a -> List(a.length()) { a.getString(it) } })
    }

    @Test
    fun aFailingProductReportNeverFailsTheCaller() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/store_products", 429, """{"success":false,"error":{"code":"RATE_LIMIT_EXCEEDED","message":"slow down"}}""")
        h.billing.available = playCatalog()
        h.core.offerings()
        advanceUntilIdle()
        assertEquals(1, h.transport.requestsTo("POST client/store_products").size)
    }

    @Test
    fun offeringsStillReturnWhenBillingIsUnavailable() = runTest {
        val h = Harness(eagerScope())
        h.billing.unavailableCode = BillingResponseCode.BILLING_UNAVAILABLE
        val packages = h.core.offerings().current!!.packages
        advanceUntilIdle()
        assertEquals(4, packages.size)
        assertTrue(packages.none { it.isAvailable })
        assertTrue(h.transport.requestsTo("POST client/store_products").isEmpty())
    }

    @Test
    fun purchasePostsBeforeReturningSuccessAndNeverAcknowledges() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-abc", "pro")))

        val result = h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)

        assertTrue(result is PurchaseResult.Success)
        assertEquals(true, (result as PurchaseResult.Success).customerInfo.entitlements.active.containsKey("pro"))
        val launch = h.billing.launches.single()
        assertEquals("token-monthly", launch.offerToken)
        assertEquals("6f1c1c3e-0f4b-4d8a-9a3e-2b7f6c0d9a11", launch.accountId)
        assertNull(launch.replacement)
        val body = h.transport.bodyOf("POST client/purchases")
        assertEquals("PLAY_STORE", body.getString("store"))
        assertEquals("tok-abc", body.getString("purchase_token"))
        assertEquals("pro:monthly", body.getString("store_product_id"))
        assertEquals("default", body.getString("presented_offering_id"))
        val paths = h.transport.requests.map { it.url.substringAfter("/v1/") }.toSet()
        assertTrue(paths.all { it in setOf("client/customer", "client/offerings", "client/purchases", "client/store_products") })
    }

    @Test
    fun oneTimeProductsPostThePlainProductId() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("coins")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-coins", "coins_100")))
        h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        assertEquals("coins_100", h.transport.bodyOf("POST client/purchases").getString("store_product_id"))
        assertEquals("token-coins", h.billing.launches.single().offerToken)
    }

    @Test
    fun userCancelPostsNothing() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        val result = h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        assertEquals(PurchaseResult.UserCancelled, result)
        assertTrue(h.transport.requestsTo("POST client/purchases").isEmpty())
    }

    @Test
    fun pendingPurchaseIsPostedAndReturnedAsPending() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-p", "pro", Purchase.PurchaseState.PENDING)))
        val result = h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        assertEquals(PurchaseResult.Pending, result)
        assertEquals("tok-p", h.transport.bodyOf("POST client/purchases").getString("purchase_token"))
    }

    @Test
    fun aPurchaseWhoseFirstPostFailsStillRetriesInTheSameSession() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-x", "pro")))
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.transport.then("POST client/purchases", 200, fixture("customer_pro.json"))
        try {
            h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: ApiError) {
            assertEquals("STORE_UNAVAILABLE", e.code)
        }
        assertEquals(1, h.transport.requestsTo("POST client/purchases").size)
        advanceTimeBy(5_001)
        assertEquals(2, h.transport.requestsTo("POST client/purchases").size)
        assertEquals("tok-x", h.transport.bodyOf("POST client/purchases", 1).getString("purchase_token"))
        advanceTimeBy(3_600_000)
        assertEquals(2, h.transport.requestsTo("POST client/purchases").size)
    }

    @Test
    fun anUpdateForAnotherProductDuringACheckoutDoesNotCompleteIt() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.preceding = listOf(PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-other", "coins_100"))))
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-pro", "pro")))
        val result = h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        advanceUntilIdle()
        assertTrue(result is PurchaseResult.Success)
        val bodies = h.transport.requestsTo("POST client/purchases").indices.map { h.transport.bodyOf("POST client/purchases", it) }
        assertEquals(setOf("tok-pro", "tok-other"), bodies.map { it.getString("purchase_token") }.toSet())
        assertEquals(2, bodies.size)
        assertEquals("pro:monthly", bodies.first { it.getString("purchase_token") == "tok-pro" }.getString("store_product_id"))
        assertEquals("coins_100", bodies.first { it.getString("purchase_token") == "tok-other" }.getString("store_product_id"))
    }

    @Test
    fun anUpdateWithTheBoughtProductAndAnotherPostsEachOnce() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-other", "coins_100"), purchase("tok-pro", "pro")))
        h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        advanceUntilIdle()
        assertEquals(listOf("tok-other", "tok-pro"), h.transport.requestsTo("POST client/purchases").indices.map { h.transport.bodyOf("POST client/purchases", it).getString("purchase_token") }.sorted())
    }

    @Test
    fun aCancelledLaunchStillCompletesTheCheckoutAfterAnUnrelatedUpdate() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.preceding = listOf(PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-other", "coins_100"))))
        val result = h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
        advanceUntilIdle()
        assertEquals(PurchaseResult.UserCancelled, result)
        assertEquals(listOf("tok-other"), h.transport.requestsTo("POST client/purchases").indices.map { h.transport.bodyOf("POST client/purchases", it).getString("purchase_token") })
    }

    @Test
    fun failedPostSurfacesTheBackendError() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-x", "pro")))
        h.transport.on("POST client/purchases", 404, """{"success":false,"error":{"code":"STORE_PRODUCT_NOT_FOUND","message":"No product"}}""")
        try {
            h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: ApiError) {
            assertEquals("STORE_PRODUCT_NOT_FOUND", e.code)
        }
    }

    @Test
    fun unavailableProductNamesTheProductAndWhatToCheck() = runTest {
        val h = Harness(eagerScope())
        val webOnly = h.package_("web_only")
        try {
            h.core.purchase(activity, webOnly, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: ProductUnavailableError) {
            assertTrue(e.message!!.contains("licence tester"))
        }

        val unavailable = Harness(eagerScope()).let { it.core.offerings().current!!.packages.first { p -> p.identifier == "monthly" } }
        try {
            h.core.purchase(activity, unavailable, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: ProductUnavailableError) {
            assertEquals("pro:monthly", e.productId)
            assertTrue(e.message!!.contains("'pro:monthly'"))
            assertTrue(e.message!!.contains("testing track"))
        }
    }

    @Test
    fun billingFailuresExplainThemselves() = runTest {
        val h = Harness(eagerScope())
        val pkg = h.package_("monthly")
        h.billing.launchCode = BillingResponseCode.DEVELOPER_ERROR
        try {
            h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: BillingUnavailableError) {
            assertEquals(BillingResponseCode.DEVELOPER_ERROR, e.responseCode)
            assertTrue(e.message!!.contains("DEVELOPER_ERROR"))
            assertTrue(e.message!!.contains("signing key"))
        }
    }

    @Test
    fun replacingPassesTheOldPurchaseTokenAndMode() = runTest {
        val h = Harness(eagerScope())
        val annual = h.package_("annual")
        val monthly = h.core.offerings().current!!.packages.first { it.identifier == "monthly" }
        h.billing.owned = listOf(purchase("tok-old", "pro", acknowledged = true))
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-new", "pro")))

        h.core.purchase(activity, annual, monthly, ReplacementMode.CHARGE_PRORATED_PRICE)

        val replacement = h.billing.launches.single().replacement!!
        assertEquals("tok-old", replacement.oldPurchaseToken)
        assertEquals(ReplacementMode.CHARGE_PRORATED_PRICE.value, replacement.mode)
        assertEquals("token-annual", h.billing.launches.single().offerToken)
        assertEquals("pro:annual", h.transport.bodyOf("POST client/purchases").getString("store_product_id"))
    }

    @Test
    fun replacingWithoutAnOwnedPurchaseFailsBeforeLaunching() = runTest {
        val h = Harness(eagerScope())
        val annual = h.package_("annual")
        val monthly = h.core.offerings().current!!.packages.first { it.identifier == "monthly" }
        try {
            h.core.purchase(activity, annual, monthly, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: NothingToReplaceError) {
            assertEquals("pro", e.productId)
            assertTrue(e.message!!.contains("owns it"))
        }
        assertTrue(h.billing.launches.isEmpty())
    }

    @Test
    fun restoreSendsOwnedPurchasesWithCombinedIds() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = listOf(
            purchase("tok-1", "coins_100"),
            purchase("tok-2", "pro"),
            purchase("tok-3", "pro", Purchase.PurchaseState.PENDING),
        )
        h.core.restorePurchases()
        val body = h.transport.bodyOf("POST client/purchases/restore")
        assertEquals("PLAY_STORE", body.getString("store"))
        val purchases = body.getJSONArray("purchases")
        assertEquals(2, purchases.length())
        assertEquals("tok-1", purchases.getJSONObject(0).getString("purchase_token"))
        assertEquals("coins_100", purchases.getJSONObject(0).getString("store_product_id"))
        assertEquals("pro", purchases.getJSONObject(1).getString("store_product_id"))
    }

    @Test
    fun restoreWithNothingOwnedJustRefreshesTheCustomer() = runTest {
        val h = Harness(eagerScope())
        h.core.restorePurchases()
        assertTrue(h.transport.requestsTo("POST client/purchases/restore").isEmpty())
        assertEquals(1, h.transport.requestsTo("GET client/customer").size)
    }

    @Test
    fun restoreWithoutBillingRefreshesTheCustomerOnlyWithATestKey() = runTest {
        val test = Harness(eagerScope(), key = "pk_test_abc")
        test.billing.unavailableCode = BillingResponseCode.BILLING_UNAVAILABLE
        test.core.restorePurchases()
        assertEquals(1, test.transport.requestsTo("GET client/customer").size)
        val live = Harness(eagerScope())
        live.billing.unavailableCode = BillingResponseCode.BILLING_UNAVAILABLE
        try {
            live.core.restorePurchases()
            fail("expected BillingUnavailableError")
        } catch (e: BillingUnavailableError) {
            assertEquals(BillingResponseCode.BILLING_UNAVAILABLE, e.responseCode)
        }
    }

    @Test
    fun startingConnectsBillingAndCatchesUpOnUnacknowledgedPurchases() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = listOf(purchase("tok-late", "coins_100"), purchase("tok-done", "coins_100", acknowledged = true))
        h.core.start()
        assertTrue(h.billing.started)
        assertEquals(listOf("tok-late"), h.transport.requestsTo("POST client/purchases").map { org.json.JSONObject(it.body!!).getString("purchase_token") })
    }

    @Test
    fun closingStopsBilling() = runTest {
        val h = Harness(eagerScope())
        h.core.close()
        assertTrue(h.billing.stopped)
    }

    @Test
    fun failuresAreLoggedAsErrors() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.billing.owned = listOf(purchase("tok-open", "coins_100"))
        h.billing.onConnected()
        assertTrue(h.errors.single().contains("try again"))
        assertTrue(h.logs.none { it.contains("try again") })
    }

    @Test
    fun packageForLoadsOfferingsOnceAndFindsPackages() = runTest {
        val h = Harness(eagerScope())
        h.billing.available = playCatalog()
        assertEquals("KES 50.00", h.core.packageFor("default", "monthly").formattedPrice)
        assertEquals("coins_100", h.core.packageFor("default", "coins").product.playProductId)
        assertEquals(1, h.transport.requestsTo("GET client/offerings").size)
        try {
            h.core.packageFor("default", "nope")
            fail()
        } catch (e: PackageNotFoundError) {
            assertTrue(e.message!!.contains("'nope'"))
        }
    }

    @Test
    fun onConnectPostsOnlyUnacknowledgedPurchases() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = listOf(
            purchase("tok-done", "coins_100", acknowledged = true),
            purchase("tok-open", "coins_100"),
            purchase("tok-wait", "pro", Purchase.PurchaseState.PENDING),
        )
        h.billing.onConnected()
        advanceUntilIdle()
        val tokens = h.transport.requestsTo("POST client/purchases").map { org.json.JSONObject(it.body!!).getString("purchase_token") }
        assertEquals(h.logs.toString(), listOf("tok-open", "tok-wait"), tokens)
        assertEquals(null, h.transport.bodyOf("POST client/purchases").optString("presented_offering_id", null))
    }

    @Test
    fun onConnectFailuresAreSwallowedAndRetriedOnTheNextConnection() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.billing.owned = listOf(purchase("tok-open", "coins_100"))
        h.billing.onConnected()
        assertEquals(1, h.transport.requestsTo("POST client/purchases").size)
        h.billing.onConnected()
        assertEquals(2, h.transport.requestsTo("POST client/purchases").size)
        assertTrue(h.errors.isNotEmpty())
    }

    @Test
    fun aFailedPostIsRetriedInTheSameSessionAfter5s30sAnd5MinutesThenStops() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.billing.owned = listOf(purchase("tok-open", "coins_100"))
        h.billing.onConnected()
        val posts = { h.transport.requestsTo("POST client/purchases").size }
        assertEquals(1, posts())
        advanceTimeBy(4_999)
        assertEquals(1, posts())
        advanceTimeBy(2)
        assertEquals(2, posts())
        advanceTimeBy(30_000)
        assertEquals(3, posts())
        advanceTimeBy(300_000)
        assertEquals(4, posts())
        advanceTimeBy(3_600_000)
        assertEquals(4, posts())
    }

    @Test
    fun aRetryStopsOnSuccess() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.transport.then("POST client/purchases", 200, fixture("customer_pro.json"))
        h.billing.owned = listOf(purchase("tok-open", "coins_100"))
        h.billing.onConnected()
        advanceTimeBy(3_600_000)
        assertEquals(2, h.transport.requestsTo("POST client/purchases").size)
    }

    @Test
    fun aRetryStopsOnLogout() = runTest {
        val h = Harness(eagerScope())
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.billing.owned = listOf(purchase("tok-open", "coins_100"))
        h.billing.onConnected()
        h.core.logOut()
        advanceTimeBy(3_600_000)
        assertEquals(1, h.transport.requestsTo("POST client/purchases").size)
    }

    @Test
    fun restoreSyncsUnacknowledgedPurchasesIncludingPendingOnes() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = listOf(purchase("tok-pending", "coins_100", Purchase.PurchaseState.PENDING))
        h.core.restorePurchases()
        assertEquals("tok-pending", h.transport.bodyOf("POST client/purchases").getString("purchase_token"))
    }

    @Test
    fun restoreSendsAtMost100PurchasesPerRequest() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = (1..250).map { purchase("tok-$it", "coins_100", acknowledged = true) }
        h.core.restorePurchases()
        val sizes = h.transport.requestsTo("POST client/purchases/restore").indices.map {
            h.transport.bodyOf("POST client/purchases/restore", it).getJSONArray("purchases").length()
        }
        assertEquals(listOf(100, 100, 50), sizes)
    }

    private fun TestScope.offlineWith(expiration: String, grace: String? = null): Harness {
        val h = Harness(eagerScope())
        h.transport.offline = true
        val data = JSONObject(fixture("customer_pro.json")).getJSONObject("data")
        val pro = data.getJSONObject("entitlements").getJSONObject("active").getJSONObject("pro")
        pro.put("expiration_date", expiration).put("grace_period_expiration_date", grace ?: JSONObject.NULL)
        data.getJSONObject("entitlements").put("all", JSONObject().put("pro", pro))
        h.store.put("customer_info", data.toString())
        return h
    }

    @Test
    fun offlineEntitlementsComeFromTheCacheAndHonourExpiryAndGrace() = runTest {
        val valid = offlineWith("2999-01-01T00:00:00Z")
        assertTrue(valid.core.entitlement("pro").isActive)
        assertTrue(valid.core.isEntitled("pro"))
        assertFalse(valid.core.isEntitled("gold"))
        val expired = offlineWith("2000-01-01T00:00:00Z")
        assertFalse(expired.core.isEntitled("pro"))
        assertFalse(expired.core.entitlement("pro").willRenew)
        assertTrue(offlineWith("2000-01-01T00:00:00.123Z", grace = "2999-01-01T00:00:00Z").core.isEntitled("pro"))
    }

    @Test
    fun offlineEntitlementWithoutACacheThrows() = runTest {
        val h = Harness(eagerScope())
        h.transport.offline = true
        try {
            h.core.entitlement("pro")
            fail()
        } catch (e: NetworkError) {
        }
    }

    @Test
    fun aResponseInFlightDuringLogOutIsNotCachedOrPublished() = runTest {
        val h = Harness(eagerScope())
        h.transport.gate = CompletableDeferred()
        val pending = async(start = CoroutineStart.UNDISPATCHED) { h.core.customerInfo() }
        h.core.logOut()
        h.transport.gate!!.complete(Unit)
        pending.await()
        assertNull(h.store.get("customer_info"))
        assertTrue(h.updates.replayCache.isEmpty())
    }

    @Test
    fun purchasesCompletedOutsideTheCallArePostedAndEmitted() = runTest {
        val h = Harness(eagerScope())
        h.billing.onPurchasesUpdated(PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-ext", "coins_100"))))
        advanceUntilIdle()
        assertEquals("tok-ext", h.transport.bodyOf("POST client/purchases").getString("purchase_token"))
        assertEquals("user_42", h.updates.first().externalCustomerId)
    }

    @Test
    fun purchasesTheSdkDidNotStartAreSentWithTheBarePlayId() = runTest {
        val h = Harness(eagerScope())
        h.billing.owned = listOf(purchase("tok-sub", "pro"))
        h.billing.onConnected()
        assertEquals(listOf("pro"), h.transport.requestsTo("POST client/purchases").map { org.json.JSONObject(it.body!!).getString("store_product_id") })
        assertTrue(h.transport.requestsTo("GET client/offerings").isEmpty())
    }

    private suspend fun Harness.testPackage(identifier: String = "monthly") =
        core.offerings().current!!.packages.first { it.identifier == identifier }

    @Test
    fun testKeyMakesPackagesPlayDoesNotHaveAvailableWithTheTinkerPrice() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.billing.available = mapOf("coins_100" to playCatalog().getValue("coins_100"))
        val packages = h.core.offerings().current!!.packages.associateBy { it.identifier }
        assertTrue(packages.getValue("monthly").isAvailable)
        assertEquals("KES50.00", packages.getValue("monthly").formattedPrice)
        assertEquals("KES480.00", packages.getValue("annual").formattedPrice)
        assertEquals("KES10.00", packages.getValue("web_only").formattedPrice)
        assertEquals("P7D", packages.getValue("web_only").product.accessPeriod)
        assertTrue(packages.getValue("web_only").isAvailable)
        assertEquals("token-coins", packages.getValue("coins").offerToken)
    }

    @Test
    fun testKeyUsesTheTestStoreWhenBillingIsUnavailable() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.billing.unavailableCode = BillingResponseCode.BILLING_UNAVAILABLE
        assertTrue(h.core.offerings().current!!.packages.all { it.isAvailable })
    }

    @Test
    fun liveKeyNeverUsesTheTestStore() = runTest {
        val h = Harness(eagerScope(), key = "pk_live_abc")
        val pkg = h.testPackage()
        assertFalse(pkg.isAvailable)
        try {
            h.core.purchase(activity, pkg, null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: ProductUnavailableError) {
        }
        assertTrue(h.testStore.asked.isEmpty())
        assertTrue(h.transport.requestsTo("POST client/purchases").isEmpty())
    }

    @Test
    fun aRealPlayProductNeverUsesTheTestStore() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.billing.available = playCatalog()
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok", "pro")))
        h.core.purchase(activity, h.testPackage(), null, ReplacementMode.WITH_TIME_PRORATION)
        assertTrue(h.testStore.asked.isEmpty())
        assertEquals(1, h.billing.launches.size)
        assertEquals("PLAY_STORE", h.transport.bodyOf("POST client/purchases").getString("store"))
    }

    @Test
    fun testPurchasePostsTheTinkerProductAndReturnsCustomerInfo() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        val result = h.core.purchase(activity, h.testPackage(), null, ReplacementMode.WITH_TIME_PRORATION)
        assertEquals("user_42", (result as PurchaseResult.Success).customerInfo.externalCustomerId)
        assertEquals(listOf("Pro monthly" to "KES50.00"), h.testStore.asked)
        val body = h.transport.bodyOf("POST client/purchases")
        assertEquals(setOf("store", "offering", "package", "presented_offering_id"), body.keys().asSequence().toSet())
        assertEquals("TEST_STORE", body.getString("store"))
        assertEquals("default", body.getString("presented_offering_id"))
        assertEquals("default", body.getString("offering"))
        assertEquals("monthly", body.getString("package"))
        assertTrue(h.billing.launches.isEmpty())
        assertTrue(h.logs.any { it.contains("Test store") })
    }

    @Test
    fun failedTestPurchaseThrowsWhatAFailedPlayPurchaseThrows() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.testStore.choice = TestChoice.FAIL
        try {
            h.core.purchase(activity, h.testPackage(), null, ReplacementMode.WITH_TIME_PRORATION)
            fail()
        } catch (e: BillingUnavailableError) {
            assertEquals(BillingResponseCode.ERROR, e.responseCode)
            assertEquals("The test purchase of Pro monthly was failed on purpose in the Tinker test store.", e.message)
            assertFalse(e.message!!.contains("Play Console"))
        }
        assertTrue(h.transport.requestsTo("POST client/purchases").isEmpty())
    }

    @Test
    fun cancelledTestPurchaseReturnsUserCancelled() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.testStore.choice = TestChoice.CANCEL
        assertEquals(PurchaseResult.UserCancelled, h.core.purchase(activity, h.testPackage(), null, ReplacementMode.WITH_TIME_PRORATION))
        assertTrue(h.transport.requestsTo("POST client/purchases").isEmpty())
    }

    @Test
    fun testStorePackagesAreNotReportedAsFoundToTinker() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.core.offerings()
        advanceUntilIdle()
        assertEquals(0, h.transport.bodyOf("POST client/store_products").getJSONArray("found").length())
    }
}
