package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale

class PaywallTest {
    private val activity = Activity()

    private suspend fun Harness.offering(): Offering {
        billing.available = playCatalog()
        return core.offerings().current!!
    }

    private fun TestScope.model(
        offering: Offering,
        purchase: suspend (Activity, Package) -> PurchaseResult = { _, _ -> PurchaseResult.UserCancelled },
        restore: suspend () -> CustomerInfo = { error("no restore") },
    ) = PaywallModel(offering, this, purchase, restore).also { it.activity = activity }

    private suspend fun info(name: String) = Harness(TestScope().eagerScope()).also { it.transport.on("GET client/customer", 200, fixture(name)) }.core.customerInfo()

    @Test
    fun rowsShowNamePriceAndPeriodForAvailablePackagesOnly() = runTest {
        val saved = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val rows = model(Harness(eagerScope()).offering()).rows
            assertEquals(listOf("monthly", "annual", "coins"), rows.map { it.id })
            assertEquals(PaywallRow("monthly", "Pro monthly", "KES 50.00", "per month"), rows[0])
            assertEquals("per year", rows[1].period)
            assertEquals("", rows[2].period)
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun testStorePackagesAreRowsAndUnavailableOnesAreNot() = runTest {
        val live = Harness(eagerScope()).offering()
        assertTrue(live.packages.any { !it.isAvailable })
        assertTrue(model(live).rows.none { it.id == "web_only" })
        val test = Harness(eagerScope(), key = "pk_test_abc").offering()
        val web = model(test).rows.single { it.id == "web_only" }
        assertEquals("Access for 7 days", web.period)
    }

    @Test
    fun periodWording() = runTest {
        val base = Harness(eagerScope(), key = "pk_test_abc").offering().packages.first { it.identifier == "web_only" }
        fun period(billing: String?, access: String?) = Package(base.identifier, billing, base.product.copy(accessPeriod = access), "default", null, "x", true).periodDescription()
        assertEquals("per quarter", period("quarterly", null))
        assertEquals("per 6 months", period("semi-annual", null))
        assertEquals("per fortnight", period("fortnight", null))
        assertEquals("Access for 1 day", period(null, "P1D"))
        assertEquals("Access for 2 weeks", period(null, "P2W"))
        assertEquals("Access for 12 hours", period(null, "PT12H"))
        assertEquals("Lifetime access", period(null, "garbage"))
        assertEquals("Lifetime access", period(null, null))
    }

    @Test
    fun consumableWithoutAccessPeriodShowsThePriceAlone() = runTest {
        val base = Harness(eagerScope(), key = "pk_test_abc").offering().packages.first { it.identifier == "web_only" }
        fun period(type: String, access: String?) =
            Package(base.identifier, null, base.product.copy(productType = type, accessPeriod = access), "default", null, "x", true).periodDescription()
        assertEquals("", period("consumable", null))
        assertEquals("Lifetime access", period("non_consumable", null))
        assertEquals("Access for 7 days", period("consumable", "P7D"))
    }

    @Test
    fun titleAndSubtitleComeFromMetadataOnly() = runTest {
        val offering = Harness(eagerScope()).offering()
        assertEquals("Default", model(offering).name)
        assertNull(model(offering).title)
        val shown = model(offering.copy(metadata = mapOf("title" to "Go Pro", "subtitle" to "Everything unlocked")))
        assertEquals("Go Pro", shown.title)
        assertEquals("Everything unlocked", shown.subtitle)
        assertNull(model(offering.copy(metadata = mapOf("title" to 3, "subtitle" to ""))).title)
    }

    @Test
    fun purchaseClosesWithTheCustomerInfo() = runTest {
        val offering = Harness(eagerScope()).offering()
        val customer = info("customer_pro.json")
        val model = model(offering, purchase = { _, _ -> PurchaseResult.Success(customer) })
        model.buy("monthly")
        advanceUntilIdle()
        assertEquals(PaywallState.Closed(PaywallResult.Purchased(customer)), model.state)
        assertEquals(PaywallResult.Purchased(customer), model.result.await())
    }

    @Test
    fun buyingShowsProgressAndIgnoresASecondTap() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val model = model(Harness(eagerScope()).offering(), purchase = { _, _ -> calls++; gate.await(); PurchaseResult.UserCancelled })
        model.buy("monthly")
        advanceUntilIdle()
        assertEquals(PaywallState.Purchasing("monthly"), model.state)
        assertTrue(model.isBusy)
        model.buy("annual")
        model.restore()
        advanceUntilIdle()
        assertEquals(1, calls)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(PaywallState.Idle, model.state)
    }

    @Test
    fun userCancelKeepsThePaywallOpen() = runTest {
        val model = model(Harness(eagerScope()).offering())
        model.buy("monthly")
        advanceUntilIdle()
        assertEquals(PaywallState.Idle, model.state)
        assertTrue(!model.result.isCompleted)
    }

    @Test
    fun failureShowsTheMessageAndAllowsRetry() = runTest {
        val customer = info("customer_pro.json")
        var attempts = 0
        val model = model(Harness(eagerScope()).offering(), purchase = { _, _ ->
            if (attempts++ == 0) throw ProductUnavailableError("pro") else PurchaseResult.Success(customer)
        })
        model.buy("monthly")
        advanceUntilIdle()
        assertEquals(PaywallState.Failed(ProductUnavailableError("pro").message!!), model.state)
        model.buy("monthly")
        advanceUntilIdle()
        assertEquals(PaywallState.Closed(PaywallResult.Purchased(customer)), model.state)
    }

    @Test
    fun pendingPurchaseStaysOpenWithAMessage() = runTest {
        val model = model(Harness(eagerScope()).offering(), purchase = { _, _ -> PurchaseResult.Pending })
        model.buy("monthly")
        advanceUntilIdle()
        assertTrue(model.state is PaywallState.Failed)
        assertTrue(!model.isBusy)
    }

    @Test
    fun restoreWithAnEntitlementTheOfferingGrantsCloses() = runTest {
        val customer = info("customer_pro.json")
        val model = model(Harness(eagerScope()).offering(), restore = { customer })
        model.restore()
        advanceUntilIdle()
        assertEquals(PaywallState.Closed(PaywallResult.Restored(customer)), model.state)
    }

    @Test
    fun restoreWithoutAnEntitlementSaysNothingWasFound() = runTest {
        val offering = Harness(eagerScope()).offering()
        val unrelated = offering.copy(packages = offering.packages.filter { it.identifier == "annual" })
        for (customer in listOf(info("customer_anonymous.json"), info("customer_pro.json"))) {
            val model = model(unrelated, restore = { customer })
            model.restore()
            advanceUntilIdle()
            assertEquals(PaywallState.Failed("No purchases to restore were found."), model.state)
        }
    }

    @Test
    fun restoreFailureShowsTheMessage() = runTest {
        val model = model(Harness(eagerScope()).offering(), restore = { throw NothingToReplaceError("pro") })
        model.restore()
        advanceUntilIdle()
        assertEquals(PaywallState.Failed(NothingToReplaceError("pro").message!!), model.state)
    }

    @Test
    fun dismissClosesOnceAndALateOutcomeDoesNotReopen() = runTest {
        val gate = CompletableDeferred<Unit>()
        val model = model(Harness(eagerScope()).offering(), purchase = { _, _ -> gate.await(); PurchaseResult.UserCancelled })
        var changes = 0
        model.onChange = { changes++ }
        model.buy("monthly")
        advanceUntilIdle()
        model.dismiss()
        model.dismiss()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(PaywallState.Closed(PaywallResult.Dismissed), model.state)
        assertEquals(PaywallResult.Dismissed, model.result.await())
        assertEquals(2, changes)
    }

    @Test
    fun anonymousCustomerBuysATestStorePackageThroughThePaywall() = runTest {
        val h = Harness(eagerScope(), key = "pk_test_abc")
        h.billing.available = playCatalog()
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.presentPaywall(activity, null) }
        assertEquals(listOf("monthly", "annual", "coins", "web_only"), h.paywall.model.rows.map { it.id })
        h.paywall.model.buy("web_only")
        advanceUntilIdle()
        assertTrue(result.await() is PaywallResult.Purchased)
        assertEquals("Web only", h.testStore.asked.single().first)
        assertEquals("web_only", h.transport.bodyOf("POST client/purchases").getString("package"))
    }

    @Test
    fun aPlayPurchaseRunsThroughTheStoreFlowWithThePaywallActivity() = runTest {
        val h = Harness(eagerScope())
        h.billing.available = playCatalog()
        h.billing.outcome = PurchaseUpdate(BillingResponseCode.OK, listOf(purchase("tok-abc", "pro")))
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.presentPaywall(activity, "default") }
        h.paywall.model.buy("monthly")
        advanceUntilIdle()
        assertTrue(result.await() is PaywallResult.Purchased)
        assertEquals("token-monthly", h.billing.launches.single().offerToken)
    }

    @Test
    fun closingTheScreenReturnsDismissedAndFreesTheSlot() = runTest {
        val h = Harness(eagerScope())
        h.billing.available = playCatalog()
        val first = async(start = CoroutineStart.UNDISPATCHED) { h.core.presentPaywall(activity, null) }
        h.paywall.model.dismiss()
        assertEquals(PaywallResult.Dismissed, first.await())
        val second = async(start = CoroutineStart.UNDISPATCHED) { h.core.presentPaywall(activity, null) }
        assertEquals(2, h.paywall.shown.size)
        second.cancelAndJoin()
        assertTrue(h.paywall.model.state is PaywallState.Closed)
    }

    @Test
    fun missingOrEmptyOfferingFailsBeforeShowingAnything() = runTest {
        val h = Harness(eagerScope())
        suspend fun assertUnavailable(offering: String?) {
            try {
                h.core.presentPaywall(activity, offering)
                fail("expected OFFERING_UNAVAILABLE")
            } catch (e: ApiError) {
                assertEquals("OFFERING_UNAVAILABLE", e.code)
            }
        }
        assertUnavailable("nope")
        assertUnavailable(null)
        h.transport.on("GET client/offerings", 200, """{"success":true,"data":{"current_offering_identifier":null,"offerings":[]}}""")
        assertUnavailable(null)
        assertTrue(h.paywall.shown.isEmpty())
    }
}
