package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingFlowParams.SubscriptionUpdateParams.ReplacementMode as PlayMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** How Play charges and times a switch between base plans. */
enum class ReplacementMode(internal val value: Int) {
    WITH_TIME_PRORATION(PlayMode.WITH_TIME_PRORATION),
    CHARGE_PRORATED_PRICE(PlayMode.CHARGE_PRORATED_PRICE),
    WITHOUT_PRORATION(PlayMode.WITHOUT_PRORATION),
    CHARGE_FULL_PRICE(PlayMode.CHARGE_FULL_PRICE),
    DEFERRED(PlayMode.DEFERRED),
}

/** The outcome of [Tinker.purchase]. Errors are thrown as [TinkerError]. */
sealed interface PurchaseResult {
    /** The backend verified the purchase; [customerInfo] has the granted entitlements. */
    data class Success(val customerInfo: CustomerInfo) : PurchaseResult

    data object UserCancelled : PurchaseResult

    /** The payment is not complete (for example cash or a slow bank). The backend recorded it and grants nothing yet. */
    data object Pending : PurchaseResult
}

internal interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

internal class TinkerCore(
    publicKey: String,
    baseUrl: String?,
    sdkVersion: String,
    transport: HttpTransport,
    private val billing: BillingGateway,
    page: PaymentPage,
    wallet: WalletGateway,
    private val testStore: TestStoreDialog,
    private val store: KeyValueStore,
    private val scope: CoroutineScope,
    private val updates: MutableSharedFlow<CustomerInfo> = MutableSharedFlow(replay = 1),
    private val logError: (String) -> Unit = {},
    private val log: (String) -> Unit,
) {
    private val identity = Identity(
        store.get(ANONYMOUS_ID) ?: newAnonymousId().also { store.put(ANONYMOUS_ID, it) },
        store.get(TOKEN),
    )
    private val api = ApiClient(resolveBaseUrl(publicKey, baseUrl), publicKey, sdkVersion, transport, identity, log) { store.put(TOKEN, it) }
    val pay = TinkerPay(api, identity, page, wallet, transport, publicKey.startsWith("pk_test_"), ::customerInfo, ::accept)
    private val testKey = publicKey.startsWith("pk_test_")
    private val purchaseLock = Mutex()
    private var inFlight: CompletableDeferred<PurchaseUpdate>? = null
    private val reported = mutableSetOf<Pair<List<String>, List<String>>>()
    private var cached: CustomerInfo? = null
    private var lastOfferings: CustomerOfferings? = null

    init {
        billing.onPurchasesUpdated = ::handleUpdate
        billing.onConnected = { scope.launch { syncUnacknowledged() } }
    }

    /** Connects billing; every connection reports the purchases that are not acknowledged yet. */
    fun start() = billing.start()

    fun close() {
        billing.stop()
        scope.cancel()
    }

    suspend fun logIn(customerToken: String): CustomerInfo = logIn(customerToken, null)

    suspend fun logIn(tokenProvider: suspend () -> String): CustomerInfo = logIn(tokenProvider(), tokenProvider)

    private suspend fun logIn(customerToken: String, provider: (suspend () -> String)?): CustomerInfo {
        val previousToken = identity.token
        val previousProvider = identity.tokenProvider
        identity.token = customerToken
        identity.tokenProvider = provider
        return try {
            accept(api.call("POST", "client/login", JSONObject(), login = true)).also { store.put(TOKEN, identity.token) }
        } catch (e: Throwable) {
            identity.token = previousToken
            identity.tokenProvider = previousProvider
            store.put(TOKEN, previousToken)
            throw e
        }
    }

    fun logOut() {
        identity.token = null
        identity.tokenProvider = null
        identity.anonymousId = newAnonymousId()
        store.put(TOKEN, null)
        store.put(ANONYMOUS_ID, identity.anonymousId)
        store.put(CUSTOMER_INFO, null)
        cached = null
        updates.resetReplayCache()
    }

    suspend fun customerInfo(): CustomerInfo = try {
        accept(api.call("GET", "client/customer"))
    } catch (e: NetworkError) {
        cachedInfo() ?: throw e
    }

    suspend fun entitlement(identifier: String): EntitlementStatus =
        parseEntitlement(api.call("GET", "client/entitlements/" + java.net.URLEncoder.encode(identifier, "UTF-8").replace("+", "%20")))

    suspend fun isEntitled(identifier: String) = customerInfo().entitlements.active.containsKey(identifier)

    suspend fun setAttributes(attributes: Map<String, String?>): CustomerInfo {
        val body = JSONObject().put("attributes", JSONObject().apply { attributes.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        return accept(api.call("POST", "client/attributes", body))
    }

    suspend fun offerings(): CustomerOfferings {
        val raw = parseOfferings(api.call("GET", "client/offerings"))
        val products = raw.offerings.flatMap { it.packages }.map { it.product }.filter { it.playProductId != null }.distinctBy { it.playProductId }
        val subscriptionIds = products.filter { it.isSubscription }.map { parsePlayId(it).first }.distinct()
        val oneTimeIds = products.filterNot { it.isSubscription }.map { it.playProductId!! }.distinct()
        val play = try {
            billing.products(subscriptionIds, oneTimeIds)
        } catch (e: BillingUnavailableError) {
            logError("Play products not loaded: ${e.message}")
            null
        }
        val offerings = raw.offerings.map { offering ->
            Offering(
                offering.identifier,
                offering.displayName,
                offering.metadata,
                offering.packages.map { toPackage(offering.identifier, it, play) },
            )
        }
        if (play != null) reportProducts(offerings.flatMap { it.packages })
        return CustomerOfferings(raw.currentId, offerings, raw.experiment).also { lastOfferings = it }
    }

    suspend fun packageFor(offering: String, identifier: String): Package {
        fun find(offerings: CustomerOfferings?) =
            offerings?.offerings?.firstOrNull { it.identifier == offering }?.packages?.firstOrNull { it.identifier == identifier }
        return find(lastOfferings) ?: find(offerings()) ?: throw PackageNotFoundError(offering, identifier)
    }

    private fun toPackage(offeringId: String, pkg: RawPackage, play: Map<String, StoreProduct>?): Package {
        val product = pkg.product
        val storeProduct = product.playProductId?.let { play?.get(parsePlayId(product).first) }
        val offer = storeProduct?.let { pickOffer(it.offers, parsePlayId(product).second) }
        if (testKey && storeProduct == null) {
            val price = String.format(Locale.ROOT, "%s %.2f", pkg.currency ?: product.currency, pkg.price ?: product.price)
            return Package(pkg.identifier, pkg.billingPeriod, product, offeringId, null, price, true)
        }
        return Package(
            pkg.identifier, pkg.billingPeriod, product, offeringId,
            storeProduct?.details.takeIf { offer != null }, offer?.formattedPrice, offer != null,
            storeProduct, offer?.token,
        )
    }

    private fun reportProducts(packages: List<Package>) {
        val mapped = packages.filter { it.product.playProductId != null }
        val found = mapped.filter { it.isAvailable && !it.isTestStore }.map { it.product.playProductId!! }.distinct().sorted()
        val missing = mapped.filter { !it.isAvailable || it.isTestStore }.map { it.product.playProductId!! }.distinct().sorted()
        if (found.isEmpty() && missing.isEmpty() || !reported.add(found to missing)) return
        scope.launch {
            try {
                val body = JSONObject().put("store", STORE).put("found", JSONArray(found)).put("missing", JSONArray(missing))
                api.call("POST", "client/store_products", body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError("Store product report failed: ${e.message}")
            }
        }
    }

    suspend fun purchase(activity: Activity, pkg: Package, replacing: Package?, mode: ReplacementMode): PurchaseResult {
        val playId = pkg.product.playProductId
        val storeProduct = pkg.storeProduct
        if (pkg.isTestStore) return testPurchase(activity, pkg)
        if (playId == null || storeProduct == null || !pkg.isAvailable) throw ProductUnavailableError(playId ?: pkg.product.id)
        val accountId = (cachedInfo() ?: customerInfo()).appAccountToken
        val replacement = replacing?.let { old ->
            val oldId = parsePlayId(old.product).first
            val owned = billing.purchases().firstOrNull { it.isPurchased && oldId in it.productIds } ?: throw NothingToReplaceError(oldId)
            Replacement(owned.token, mode.value)
        }

        return purchaseLock.withLock {
            val update = CompletableDeferred<PurchaseUpdate>()
            inFlight = update
            try {
                val launchCode = billing.launch(activity, storeProduct, pkg.offerToken, accountId, replacement)
                if (launchCode != BillingResponseCode.OK) throw BillingUnavailableError(launchCode)
                val result = update.await()
                when (result.responseCode) {
                    BillingResponseCode.OK -> Unit
                    BillingResponseCode.USER_CANCELED -> return@withLock PurchaseResult.UserCancelled
                    else -> throw BillingUnavailableError(result.responseCode)
                }
                val purchase = result.purchases.firstOrNull { it.isPurchased || it.isPending }
                    ?: throw BillingUnavailableError(BillingResponseCode.ERROR)
                val info = post(purchase, pkg.offeringIdentifier, playId)
                if (purchase.isPending) PurchaseResult.Pending else PurchaseResult.Success(info)
            } finally {
                inFlight = null
            }
        }
    }

    private suspend fun testPurchase(activity: Activity, pkg: Package): PurchaseResult {
        log("Test store used for ${pkg.product.id}")
        return when (testStore.ask(activity, pkg.product.name, pkg.formattedPrice.orEmpty())) {
            TestChoice.CANCEL -> PurchaseResult.UserCancelled
            TestChoice.FAIL -> throw BillingUnavailableError(BillingResponseCode.ERROR)
            TestChoice.PURCHASE -> {
                val body = JSONObject().put("store", "TEST_STORE").put("presented_offering_id", pkg.offeringIdentifier)
                if (pkg.offeringIdentifier.isEmpty()) {
                    body.put("product_id", pkg.product.id)
                } else {
                    body.put("offering", pkg.offeringIdentifier).put("package", pkg.identifier)
                }
                PurchaseResult.Success(accept(api.call("POST", "client/purchases", body)))
            }
        }
    }

    suspend fun restorePurchases(): CustomerInfo {
        val owned = try {
            billing.purchases().filter { it.isPurchased }
        } catch (e: BillingUnavailableError) {
            if (!testKey) throw e
            emptyList()
        }
        if (owned.isEmpty()) return customerInfo()
        val entries = JSONArray()
        owned.forEach { purchase ->
            entries.put(
                JSONObject().put("purchase_token", purchase.token).put("store_product_id", purchase.productIds.first()),
            )
        }
        return accept(api.call("POST", "client/purchases/restore", JSONObject().put("store", STORE).put("purchases", entries)))
    }

    private fun handleUpdate(update: PurchaseUpdate) {
        val waiting = inFlight
        if (waiting != null) {
            waiting.complete(update)
            return
        }
        if (update.responseCode == BillingResponseCode.OK) scope.launch { update.purchases.forEach { postQuietly(it) } }
    }

    private suspend fun syncUnacknowledged() {
        try {
            billing.purchases().filter { !it.isAcknowledged }.forEach { postQuietly(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("Unacknowledged purchase sync failed: ${e.message}")
        }
    }

    private suspend fun postQuietly(purchase: StorePurchase) {
        if (!purchase.isPurchased && !purchase.isPending) return
        try {
            post(purchase, null, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("Posting purchase failed, will retry on next connection: ${e.message}")
        }
    }

    private suspend fun post(purchase: StorePurchase, offeringId: String?, productId: String?) =
        postPurchase(purchase.token, productId ?: purchase.productIds.first(), offeringId)

    private suspend fun postPurchase(token: String, productId: String, offeringId: String?): CustomerInfo {
        val body = JSONObject().put("store", STORE).put("purchase_token", token).put("store_product_id", productId)
        offeringId?.let { body.put("presented_offering_id", it) }
        return accept(api.call("POST", "client/purchases", body))
    }

    private fun cachedInfo(): CustomerInfo? =
        cached ?: store.get(CUSTOMER_INFO)?.let { runCatching { parseCustomerInfo(JSONObject(it)) }.getOrNull() }?.also { cached = it }

    private suspend fun accept(data: JSONObject): CustomerInfo {
        val info = parseCustomerInfo(data)
        cached = info
        store.put(CUSTOMER_INFO, data.toString())
        updates.emit(info)
        return info
    }

    private fun newAnonymousId() = "\$anonymous:" + UUID.randomUUID().toString().lowercase()

    private fun parsePlayId(product: Product): Pair<String, String?> {
        val id = product.playProductId!!
        return if (product.isSubscription) splitPlayId(id) else id to null
    }

    private companion object {
        const val STORE = "PLAY_STORE"
        const val ANONYMOUS_ID = "anonymous_id"
        const val TOKEN = "customer_token"
        const val CUSTOMER_INFO = "customer_info"
    }
}
