package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PurchaseCallbacksTest {
    private val activity = Activity()
    private val pending = Purchase.PurchaseState.PENDING

    private suspend fun Harness.pkg(identifier: String): Package {
        billing.available = playCatalog()
        return core.offerings().current!!.packages.first { it.identifier == identifier }
    }

    private fun Harness.tokens() = transport.requestsTo("POST client/purchases").indices.map { transport.bodyOf("POST client/purchases", it).getString("purchase_token") }

    private fun update(vararg purchases: StorePurchase) = PurchaseUpdate(BillingResponseCode.OK, purchases.toList())

    private suspend fun Harness.checkout(replacing: Package? = null, to: String = "monthly") = pkg(to).let { target ->
        billing.respond = false
        core.customerInfo()
        target to replacing
    }

    @Test
    fun aResyncPostsTheCompletionOverTheCachedPendingState() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await())
        h.billing.owned = listOf(purchase("tok-p", "pro"))
        h.core.resync()
        advanceUntilIdle()
        assertEquals(listOf("tok-p", "tok-p"), h.tokens())
    }

    private fun basePlanChange(mode: ReplacementMode) = runTest {
        val h = Harness(eagerScope())
        val old = h.pkg("monthly")
        val target = h.pkg("annual")
        h.billing.owned = listOf(purchase("tok-old", "pro", acknowledged = true))
        h.billing.respond = false
        h.core.customerInfo()
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.purchase(activity, target, old, mode) } }
        h.billing.onPurchasesUpdated(update(purchase("tok-old", "pro", acknowledged = true)))
        advanceUntilIdle()
        assertTrue(!result.isCompleted)
        h.billing.onPurchasesUpdated(PurchaseUpdate(BillingResponseCode.USER_CANCELED, emptyList()))
        advanceUntilIdle()
        assertEquals(PurchaseResult.UserCancelled, result.await().getOrNull())
    }

    @Test
    fun theExistingPurchaseDoesNotCompleteACancelledDeferredBasePlanChange() = basePlanChange(ReplacementMode.DEFERRED)

    @Test
    fun theExistingPurchaseDoesNotCompleteACancelledBasePlanChange() = basePlanChange(ReplacementMode.WITH_TIME_PRORATION)

    @Test
    fun aDeferredBasePlanChangeIsPendingAndPostsTheNewToken() = runTest {
        val h = Harness(eagerScope())
        val old = h.pkg("monthly")
        val target = h.pkg("annual")
        h.billing.owned = listOf(purchase("tok-old", "pro", acknowledged = true))
        h.billing.respond = false
        h.core.customerInfo()
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.purchase(activity, target, old, ReplacementMode.DEFERRED) } }
        h.billing.onPurchasesUpdated(update(purchase("tok-new", "pro")))
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await().getOrNull())
        assertEquals(listOf("tok-new"), h.tokens())
    }

    @Test
    fun aResyncDuringThePendingPostPostsTheCompletionWithItsOffering() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val gate = CompletableDeferred<Unit>()
        h.transport.gate = gate
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        advanceUntilIdle()
        h.billing.owned = listOf(purchase("tok-p", "pro"))
        h.core.resync()
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await())
        assertEquals(listOf("tok-p", "tok-p"), h.tokens())
        assertEquals(
            h.transport.bodyOf("POST client/purchases", 0).optString("presented_offering_id"),
            h.transport.bodyOf("POST client/purchases", 1).optString("presented_offering_id"),
        )
    }

    @Test
    fun twoPurchasesOfTheCheckoutProductInOneCallbackAreBothPosted() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-a", "pro"), purchase("tok-b", "pro")))
        advanceUntilIdle()
        assertTrue(result.await() is PurchaseResult.Success)
        assertEquals(setOf("tok-a", "tok-b"), h.tokens().toSet())
    }

    @Test
    fun anotherPurchaseOfTheSameProductDoesNotInheritTheCheckoutBasePlan() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val gate = CompletableDeferred<Unit>()
        h.transport.gate = gate
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        advanceUntilIdle()
        h.billing.onPurchasesUpdated(update(purchase("tok-annual", "pro")))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await())
        val bodies = h.transport.requestsTo("POST client/purchases").indices.map { h.transport.bodyOf("POST client/purchases", it) }
        val other = bodies.single { it.getString("purchase_token") == "tok-annual" }
        assertEquals("pro", other.getString("store_product_id"))
        assertTrue(!other.has("presented_offering_id"))
        assertEquals("pro:monthly", bodies.first { it.getString("purchase_token") == "tok-p" }.getString("store_product_id"))
    }

    @Test
    fun backToBackPendingAndCompletedCallbacksKeepTheOfferingAndBasePlan() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        runCurrent()
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        advanceUntilIdle()
        result.await()
        val bodies = h.transport.requestsTo("POST client/purchases").indices.map { h.transport.bodyOf("POST client/purchases", it) }
        assertTrue(bodies.isNotEmpty())
        bodies.forEach {
            assertEquals("pro:monthly", it.getString("store_product_id"))
            assertEquals(target.offeringIdentifier, it.getString("presented_offering_id"))
        }
    }

    @Test
    fun aCompletionBeforeThePendingPostStartsIsPostedOnce() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await())
        assertEquals(listOf("tok-p"), h.tokens())
    }

    @Test
    fun aCompletionDuringThePendingPostIsPostedAndPublished() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val published = mutableListOf<CustomerInfo>()
        val collector = eagerScope().launch { h.updates.collect { published += it } }
        val gate = CompletableDeferred<Unit>()
        h.transport.gate = gate
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        advanceUntilIdle()
        assertEquals(1, h.tokens().size)
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        val before = published.size
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await())
        assertEquals(listOf("tok-p", "tok-p"), h.tokens())
        assertTrue(published.size >= before + 2)
        collector.cancelAndJoin()
    }

    @Test
    fun aCompletionDuringAFailingPendingPostIsPostedAtOnce() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val gate = CompletableDeferred<Unit>()
        h.transport.gate = gate
        h.transport.on("POST client/purchases", 502, """{"success":false,"error":{"code":"STORE_UNAVAILABLE","message":"try again"}}""")
        h.transport.then("POST client/purchases", 200, fixture("customer_pro.json"))
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) } }
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        advanceUntilIdle()
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        gate.complete(Unit)
        runCurrent()
        assertTrue(result.await().exceptionOrNull() is ApiError)
        assertEquals(2, h.tokens().size)
        advanceTimeBy(3_600_000)
        assertEquals(2, h.tokens().size)
    }

    @Test
    fun aCompletionAfterThePendingResultIsPosted() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await())
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        advanceUntilIdle()
        assertEquals(listOf("tok-p", "tok-p"), h.tokens())
    }

    @Test
    fun aStalePendingUpdateAfterTheCompletionDoesNotReplaceIt() = runTest {
        val h = Harness(eagerScope())
        val gate = CompletableDeferred<Unit>()
        h.core.customerInfo()
        h.transport.gate = gate
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro", pending)))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("tok-p", "tok-p"), h.tokens())
    }

    @Test
    fun twoIdenticalUpdatesInQuickSuccessionPostOnce() = runTest {
        val h = Harness(eagerScope())
        val gate = CompletableDeferred<Unit>()
        h.core.customerInfo()
        h.transport.gate = gate
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("tok-p"), h.tokens())
    }

    @Test
    fun anUpdateWithSeveralPurchasesPostsEachOnceWhileTheCheckoutPosts() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        h.billing.onPurchasesUpdated(update(purchase("tok-o", "coins_100"), purchase("tok-p", "pro", pending), purchase("tok-q", "other")))
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await())
        assertEquals(setOf("tok-o", "tok-p", "tok-q"), h.tokens().toSet())
        assertEquals(3, h.tokens().size)
    }

    @Test
    fun anUpdateAfterTheCallerCancelledIsPostedInTheBackground() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async(start = CoroutineStart.UNDISPATCHED) { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) }
        result.cancelAndJoin()
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        advanceUntilIdle()
        assertEquals(listOf("tok-p"), h.tokens())
    }

    @Test
    fun anUpdateAfterCloseIsIgnoredAndTheCheckoutFails() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.purchase(activity, target, null, ReplacementMode.WITH_TIME_PRORATION) } }
        h.core.close()
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        advanceUntilIdle()
        assertTrue(result.await().exceptionOrNull() is BillingUnavailableError)
        assertTrue(h.tokens().isEmpty())
    }

    private suspend fun Harness.deferred(): Pair<Package, Package> {
        val old = pkg("monthly")
        val target = core.offerings().current!!.packages.first { it.identifier == "coins" }
        billing.owned = listOf(purchase("tok-old", "pro", acknowledged = true))
        billing.respond = false
        core.customerInfo()
        return target to old
    }

    private fun kotlinx.coroutines.test.TestScope.startDeferred(h: Harness, target: Package, old: Package) =
        async(start = CoroutineStart.UNDISPATCHED) { runCatching { h.core.purchase(activity, target, old, ReplacementMode.DEFERRED) } }

    @Test
    fun anUnrelatedUpdateDoesNotMakeACancelledDeferredReplacementPending() = runTest {
        val h = Harness(eagerScope())
        val (target, old) = h.deferred()
        val result = startDeferred(h, target, old)
        h.billing.onPurchasesUpdated(update(purchase("tok-x", "other")))
        h.billing.onPurchasesUpdated(update(purchase("tok-old", "pro", acknowledged = true)))
        advanceUntilIdle()
        assertTrue(!result.isCompleted)
        h.billing.onPurchasesUpdated(PurchaseUpdate(BillingResponseCode.USER_CANCELED, emptyList()))
        advanceUntilIdle()
        assertEquals(PurchaseResult.UserCancelled, result.await().getOrNull())
        assertEquals(listOf("tok-x", "tok-old"), h.tokens())
    }

    @Test
    fun anErrorAfterAnUnrelatedUpdateStillFailsTheDeferredReplacement() = runTest {
        val h = Harness(eagerScope())
        val (target, old) = h.deferred()
        val result = startDeferred(h, target, old)
        h.billing.onPurchasesUpdated(update(purchase("tok-x", "other")))
        h.billing.onPurchasesUpdated(PurchaseUpdate(BillingResponseCode.ERROR, emptyList()))
        advanceUntilIdle()
        assertTrue(result.await().exceptionOrNull() is BillingUnavailableError)
        assertEquals(listOf("tok-x"), h.tokens())
    }

    @Test
    fun theDeferredCallbackWithTheOldProductAndANewTokenIsPendingAndPosted() = runTest {
        val h = Harness(eagerScope())
        val (target, old) = h.deferred()
        val result = startDeferred(h, target, old)
        h.billing.onPurchasesUpdated(update(purchase("tok-x", "other")))
        h.billing.onPurchasesUpdated(update(purchase("tok-new", "pro")))
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await().getOrNull())
        assertEquals(listOf("tok-x", "tok-new"), h.tokens())
    }

    @Test
    fun theDeferredReplacementStillCompletesOnAnEmptyOkUpdate() = runTest {
        val h = Harness(eagerScope())
        val (target, old) = h.deferred()
        val result = startDeferred(h, target, old)
        h.billing.onPurchasesUpdated(update())
        advanceUntilIdle()
        assertEquals(PurchaseResult.Pending, result.await().getOrNull())
    }

    @Test
    fun theCustomerPaywallShowsPendingThenSeesTheCompletion() = runTest {
        val h = Harness(eagerScope())
        val (target, _) = h.checkout()
        val offering = h.core.offerings().current!!
        val model = PaywallModel(offering, this, { a, p -> h.core.purchase(a, p, null, ReplacementMode.WITH_TIME_PRORATION) }, { error("no restore") }).also { it.activity = activity }
        h.billing.respond = true
        h.billing.outcome = update(purchase("tok-p", "pro", pending))
        model.buy("monthly")
        advanceUntilIdle()
        assertTrue(model.state is PaywallState.Failed)
        assertTrue(!model.isBusy)
        h.billing.onPurchasesUpdated(update(purchase("tok-p", "pro")))
        advanceUntilIdle()
        assertEquals(listOf("tok-p", "tok-p"), h.tokens())
        assertTrue(!model.isBusy)
    }
}
