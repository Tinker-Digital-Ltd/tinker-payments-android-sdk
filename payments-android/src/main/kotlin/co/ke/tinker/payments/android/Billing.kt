package co.ke.tinker.payments.android

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

internal class Offer(val basePlanId: String?, val offerId: String?, val token: String?, val formattedPrice: String?)

internal class StoreProduct(val details: ProductDetails?, val offers: List<Offer>)

internal class StorePurchase(
    val token: String,
    val productIds: List<String>,
    val state: Int,
    val isAcknowledged: Boolean,
) {
    val isPurchased get() = state == Purchase.PurchaseState.PURCHASED
    val isPending get() = state == Purchase.PurchaseState.PENDING
}

internal class ProductQueryError(val code: Int) : Exception("Play could not list the products: ${billingCodeName(code)} ($code)")

internal class PurchaseUpdate(val responseCode: Int, val purchases: List<StorePurchase>)

internal class Replacement(val oldPurchaseToken: String, val mode: Int)

internal interface BillingGateway {
    var onPurchasesUpdated: (PurchaseUpdate) -> Unit
    var onConnected: () -> Unit

    fun start()

    fun stop()

    suspend fun products(subscriptionIds: List<String>, oneTimeIds: List<String>): Map<String, StoreProduct>

    suspend fun launch(activity: Activity, product: StoreProduct, offerToken: String?, accountId: String, replacement: Replacement?): Int

    suspend fun purchases(): List<StorePurchase>
}

internal fun splitPlayId(id: String): Pair<String, String?> =
    id.substringBefore(':') to id.substringAfter(':', "").ifEmpty { null }

internal fun pickOffer(offers: List<Offer>, basePlanId: String?): Offer? {
    val matching = offers.filter { basePlanId == null || it.basePlanId == basePlanId }
    return matching.firstOrNull { it.offerId == null } ?: matching.firstOrNull()
}

internal suspend fun awaitSetup(timeoutMs: Long, start: (finished: (Int) -> Unit, disconnected: () -> Unit) -> Unit): Int =
    withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { continuation ->
            val done = AtomicBoolean()
            val settle = { code: Int -> if (done.compareAndSet(false, true)) continuation.resume(code) }
            start(settle) { settle(BillingResponseCode.SERVICE_DISCONNECTED) }
        }
    } ?: BillingResponseCode.SERVICE_TIMEOUT

internal class PlayBillingGateway(
    context: Context,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
) : BillingGateway {
    override var onPurchasesUpdated: (PurchaseUpdate) -> Unit = {}
    override var onConnected: () -> Unit = {}

    private val client = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases ->
            log("Purchases updated: ${billingCodeName(result.responseCode)}")
            onPurchasesUpdated(PurchaseUpdate(result.responseCode, purchases.orEmpty().map { it.toStorePurchase() }))
        }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().enablePrepaidPlans().build())
        .build()

    private val connectLock = Mutex()
    private var reconnecting: Job? = null

    override fun start() {
        reconnect()
    }

    override fun stop() {
        reconnecting?.cancel()
        client.endConnection()
    }

    private fun reconnect() {
        if (reconnecting?.isActive == true) return
        reconnecting = scope.launch {
            var backoff = 1_000L
            while (isActive) {
                val code = connect()
                if (code == BillingResponseCode.OK || code !in RETRYABLE) return@launch
                delay(backoff)
                backoff = minOf(backoff * 2, 60_000L)
            }
        }
    }

    private suspend fun connect(): Int = connectLock.withLock {
        if (client.isReady) return@withLock BillingResponseCode.OK
        awaitSetup(SETUP_TIMEOUT_MS) { finished, disconnected ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    log("Billing connected: ${billingCodeName(result.responseCode)}")
                    if (result.responseCode == BillingResponseCode.OK) onConnected()
                    finished(result.responseCode)
                }

                override fun onBillingServiceDisconnected() {
                    log("Billing disconnected")
                    disconnected()
                    reconnect()
                }
            })
        }
    }

    private suspend fun ready(): BillingClient {
        val code = connect()
        if (code != BillingResponseCode.OK) throw BillingUnavailableError(code)
        return client
    }

    override suspend fun products(subscriptionIds: List<String>, oneTimeIds: List<String>): Map<String, StoreProduct> {
        val client = ready()
        val found = mutableMapOf<String, StoreProduct>()
        for ((type, ids) in listOf(BillingClient.ProductType.SUBS to subscriptionIds, BillingClient.ProductType.INAPP to oneTimeIds)) {
            if (ids.isEmpty()) continue
            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(ids.map { QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type).build() })
                .build()
            val result = client.queryProductDetails(params)
            if (result.billingResult.responseCode != BillingResponseCode.OK) throw ProductQueryError(result.billingResult.responseCode)
            result.productDetailsList.orEmpty().forEach { found[it.productId] = it.toStoreProduct() }
        }
        return found
    }

    override suspend fun launch(
        activity: Activity,
        product: StoreProduct,
        offerToken: String?,
        accountId: String,
        replacement: Replacement?,
    ): Int {
        ready()
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(product.details!!)
            .apply { offerToken?.let(::setOfferToken) }
            .build()
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .setObfuscatedAccountId(accountId)
            .apply {
                replacement?.let {
                    setSubscriptionUpdateParams(
                        BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                            .setOldPurchaseToken(it.oldPurchaseToken)
                            .setSubscriptionReplacementMode(it.mode)
                            .build(),
                    )
                }
            }
            .build()
        return withContext(Dispatchers.Main) { client.launchBillingFlow(activity, params).responseCode }
    }

    override suspend fun purchases(): List<StorePurchase> {
        val client = ready()
        return listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP).flatMap { type ->
            val result = client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build())
            if (result.billingResult.responseCode != BillingResponseCode.OK) throw BillingUnavailableError(result.billingResult.responseCode)
            result.purchasesList.map { it.toStorePurchase() }
        }
    }

    private fun Purchase.toStorePurchase() = StorePurchase(purchaseToken, products, purchaseState, isAcknowledged)

    private fun ProductDetails.toStoreProduct(): StoreProduct {
        val subscriptionOffers = subscriptionOfferDetails.orEmpty().map {
            Offer(it.basePlanId, it.offerId, it.offerToken, it.pricingPhases.pricingPhaseList.lastOrNull()?.formattedPrice)
        }
        val oneTimeOffers = oneTimePurchaseOfferDetailsList.orEmpty().map {
            Offer(null, it.offerId, it.offerToken, it.formattedPrice)
        }
        return StoreProduct(this, subscriptionOffers + oneTimeOffers)
    }

    private companion object {
        const val SETUP_TIMEOUT_MS = 30_000L
        val RETRYABLE = setOf(
            BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingResponseCode.SERVICE_DISCONNECTED,
            BillingResponseCode.SERVICE_TIMEOUT,
            BillingResponseCode.NETWORK_ERROR,
            BillingResponseCode.ERROR,
        )
    }
}
