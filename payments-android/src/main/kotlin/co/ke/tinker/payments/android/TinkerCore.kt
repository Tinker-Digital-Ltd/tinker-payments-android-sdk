package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingFlowParams.SubscriptionUpdateParams.ReplacementMode as PlayMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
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

internal class FileStore(private val file: File) : KeyValueStore {
    private val values = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    @Synchronized
    override fun get(key: String): String? = values.optString(key).ifEmpty { null }

    @Synchronized
    override fun put(key: String, value: String?) {
        if (value == null) values.remove(key) else values.put(key, value)
        runCatching {
            val temp = File(file.path + ".tmp")
            temp.writeText(values.toString())
            temp.renameTo(file)
        }
    }
}

internal class TinkerCore(
    private val publicKey: String,
    baseUrl: String?,
    sdkVersion: String,
    transport: HttpTransport,
    private val billing: BillingGateway,
    private val page: PaymentPage,
    wallet: WalletGateway,
    private val testStore: TestStoreDialog,
    private val store: KeyValueStore,
    private val scope: CoroutineScope,
    private val updates: MutableSharedFlow<CustomerInfo> = MutableSharedFlow(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST),
    private val logError: (String) -> Unit = {},
    private val log: (String) -> Unit,
) {
    private val identity = Identity(
        store.get(ANONYMOUS_ID) ?: newAnonymousId().also { store.put(ANONYMOUS_ID, it) },
        store.get(TOKEN),
    )
    private val api = ApiClient(resolveBaseUrl(publicKey, baseUrl), publicKey, sdkVersion, transport, identity, log) { store.put(TOKEN, it) }
    private val testMode = publicKey.startsWith("pk_test_")
    val pay = TinkerPay(api, identity, page, wallet, transport, testMode, ::customerInfo, ::load)
    private var epoch = 0
    private val purchaseLock = Mutex()
    private var inFlight: Triple<String, CompletableDeferred<PurchaseUpdate>, Boolean>? = null
    private val reported = mutableSetOf<Pair<List<String>, List<String>>>()
    private var cached: CustomerInfo? = null
    private var lastOfferings: CustomerOfferings? = null

    init {
        billing.onPurchasesUpdated = ::handleUpdate
        billing.onConnected = { scope.launch { syncUnacknowledged { billing.purchases() } } }
    }

    fun start() = billing.start()

    fun close() {
        inFlight?.second?.complete(PurchaseUpdate(BillingResponseCode.SERVICE_DISCONNECTED, emptyList()))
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
        epoch++
        lastOfferings = null
        return try {
            load("POST", "client/login", JSONObject(), login = true).also { store.put(TOKEN, identity.token) }
        } catch (e: Throwable) {
            epoch++
            identity.token = previousToken
            identity.tokenProvider = previousProvider
            store.put(TOKEN, previousToken)
            throw e
        } finally {
            scope.launch { syncUnacknowledged { billing.purchases() } }
        }
    }

    fun logOut() {
        epoch++
        lastOfferings = null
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
        load("GET", "client/customer")
    } catch (e: NetworkError) {
        cachedInfo() ?: throw e
    }

    suspend fun entitlement(identifier: String): EntitlementStatus = try {
        parseEntitlement(api.call("GET", "client/entitlements/" + encode(identifier)))
    } catch (e: NetworkError) {
        cachedInfo()?.let { cachedEntitlement(identifier, it) } ?: throw e
    }

    suspend fun isEntitled(identifier: String) = entitlement(identifier).isActive

    private fun cachedEntitlement(identifier: String, info: CustomerInfo): EntitlementStatus {
        val status = info.entitlements.all[identifier]
            ?: return EntitlementStatus(identifier, false, false, "NORMAL", null, null, null, null, null, null, null, null, false)
        val end = listOfNotNull(status.expirationDate, status.gracePeriodExpirationDate).mapNotNull(::epochMillis).maxOrNull()
        return if (status.isActive && (end == null || end > System.currentTimeMillis())) status else status.copy(isActive = false, willRenew = false)
    }

    private fun epochMillis(iso: String): Long? = runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(iso.take(19))?.time
    }.getOrNull()

    suspend fun presentPaywall(activity: Activity, offering: String?, returnUrl: String?): CustomerInfo {
        val token = identity.token ?: throw LoginRequiredError()
        val query = listOfNotNull("pk" to publicKey, "token" to token, "return_url" to (returnUrl ?: PAYWALL_RETURN_URL), offering?.let { "offering" to it })
            .joinToString("&") { "${it.first}=${encode(it.second)}" }
        val session = page.open(activity, "$PAYWALL_URL?$query")
        try {
            session.returned.await()
        } finally {
            session.finish()
        }
        return customerInfo()
    }

    suspend fun setAttributes(attributes: Map<String, String?>): CustomerInfo {
        val body = JSONObject().put("attributes", JSONObject().apply { attributes.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        return load("POST", "client/attributes", body)
    }

    suspend fun offerings(): CustomerOfferings {
        val started = epoch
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
        return CustomerOfferings(raw.currentId, offerings, raw.experiment).also { if (started == epoch) lastOfferings = it }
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
        if (testMode && storeProduct == null) {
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
        if (pkg.isTestStore && testMode) return testPurchase(activity, pkg)
        if (playId == null || storeProduct == null || !pkg.isAvailable) throw ProductUnavailableError(playId ?: pkg.product.id)
        val accountId = (cachedInfo() ?: customerInfo()).appAccountToken
        val replacement = replacing?.let { old ->
            val oldId = parsePlayId(old.product).first
            val owned = billing.purchases().firstOrNull { it.isPurchased && oldId in it.productIds } ?: throw NothingToReplaceError(oldId)
            Replacement(owned.token, mode.value)
        }

        return purchaseLock.withLock {
            val sku = parsePlayId(pkg.product).first
            val update = CompletableDeferred<PurchaseUpdate>()
            val deferred = replacement?.mode == ReplacementMode.DEFERRED.value
            inFlight = Triple(sku, update, deferred)
            suspend fun fail(code: Int): Nothing {
                if (code == BillingResponseCode.ITEM_ALREADY_OWNED) {
                    inFlight = null
                    syncUnacknowledged { billing.purchases() }
                }
                throw BillingUnavailableError(code)
            }
            try {
                val launchCode = billing.launch(activity, storeProduct, pkg.offerToken, accountId, replacement)
                if (launchCode != BillingResponseCode.OK) fail(launchCode)
                val result = update.await()
                when (result.responseCode) {
                    BillingResponseCode.OK -> Unit
                    BillingResponseCode.USER_CANCELED -> return@withLock PurchaseResult.UserCancelled
                    else -> fail(result.responseCode)
                }
                val purchase = result.purchases.firstOrNull { sku in it.productIds && (it.isPurchased || it.isPending) }
                    ?: if (deferred) return@withLock PurchaseResult.Pending else throw BillingUnavailableError(BillingResponseCode.ERROR)
                val started = epoch
                val info = try {
                    post(purchase, pkg.offeringIdentifier, playId)
                } catch (e: Exception) {
                    retryLater(purchase, pkg.offeringIdentifier, playId, started)
                    throw e
                }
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
            TestChoice.FAIL -> throw BillingUnavailableError(
                BillingResponseCode.ERROR,
                "The test purchase of ${pkg.product.id} was failed on purpose in the Tinker test store. Choose Purchase in the dialog to complete it.",
            )
            TestChoice.PURCHASE -> {
                val body = JSONObject().put("store", "TEST_STORE").put("presented_offering_id", pkg.offeringIdentifier)
                body.put("offering", pkg.offeringIdentifier).put("package", pkg.identifier)
                PurchaseResult.Success(load("POST", "client/purchases", body))
            }
        }
    }

    suspend fun restorePurchases(): CustomerInfo {
        val all = try {
            billing.purchases()
        } catch (e: BillingUnavailableError) {
            if (!testMode) throw e
            emptyList()
        }
        syncUnacknowledged { all }
        val owned = all.filter { it.isPurchased }
        if (owned.isEmpty()) return customerInfo()
        var info: CustomerInfo? = null
        for (chunk in owned.chunked(RESTORE_CHUNK)) {
            val entries = JSONArray()
            chunk.forEach { purchase ->
                entries.put(JSONObject().put("purchase_token", purchase.token).put("store_product_id", purchase.productIds.first()))
            }
            info = load("POST", "client/purchases/restore", JSONObject().put("store", STORE).put("purchases", entries))
        }
        return info!!
    }

    private fun handleUpdate(update: PurchaseUpdate) {
        val (product, waiting, deferred) = inFlight ?: Triple(null, null, false)
        val ours = waiting != null && (update.responseCode != BillingResponseCode.OK || deferred || update.purchases.any { product in it.productIds })
        if (ours) waiting?.complete(update)
        if (update.responseCode != BillingResponseCode.OK) return
        val rest = if (ours) update.purchases.filter { product !in it.productIds } else update.purchases
        if (rest.isNotEmpty()) scope.launch { rest.forEach { postQuietly(it) } }
    }

    private suspend fun syncUnacknowledged(purchases: suspend () -> List<StorePurchase>) {
        try {
            val busy = inFlight?.first
            purchases().filter { !it.isAcknowledged && (busy == null || busy !in it.productIds) }.forEach { postQuietly(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("Unacknowledged purchase sync failed: ${e.message}")
        }
    }

    private suspend fun postQuietly(purchase: StorePurchase) {
        if (!purchase.isPurchased && !purchase.isPending) return
        val started = epoch
        if (tryPost(purchase, null, null)) return
        retryLater(purchase, null, null, started)
    }

    private fun retryLater(purchase: StorePurchase, offeringId: String?, productId: String?, started: Int) {
        scope.launch {
            for (wait in POST_RETRY_MS) {
                delay(wait)
                if (started != epoch || tryPost(purchase, offeringId, productId)) return@launch
            }
        }
    }

    private suspend fun tryPost(purchase: StorePurchase, offeringId: String?, productId: String?): Boolean = try {
        post(purchase, offeringId, productId)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logError("Posting purchase failed, will retry: ${e.message}")
        false
    }

    private suspend fun post(purchase: StorePurchase, offeringId: String?, productId: String?) =
        postPurchase(purchase.token, productId ?: purchase.productIds.first(), offeringId)

    private suspend fun postPurchase(token: String, productId: String, offeringId: String?): CustomerInfo {
        val body = JSONObject().put("store", STORE).put("purchase_token", token).put("store_product_id", productId)
        offeringId?.let { body.put("presented_offering_id", it) }
        return load("POST", "client/purchases", body)
    }

    private fun cachedInfo(): CustomerInfo? =
        cached ?: store.get(CUSTOMER_INFO)?.let { runCatching { parseCustomerInfo(JSONObject(it)) }.getOrNull() }?.also { cached = it }

    private suspend fun load(method: String, path: String, body: JSONObject? = null, login: Boolean = false): CustomerInfo {
        val started = epoch
        val data = api.call(method, path, body, login)
        val info = parseCustomerInfo(data)
        if (started != epoch) return info
        cached = info
        store.put(CUSTOMER_INFO, data.toString())
        updates.tryEmit(info)
        return info
    }

    private fun newAnonymousId() = "\$anonymous:" + UUID.randomUUID().toString().lowercase()

    private fun parsePlayId(product: Product): Pair<String, String?> {
        val id = product.playProductId!!
        return if (product.isSubscription) splitPlayId(id) else id to null
    }

    private companion object {
        const val STORE = "PLAY_STORE"
        const val RESTORE_CHUNK = 100
        val POST_RETRY_MS = listOf(5_000L, 30_000L, 300_000L)
        const val ANONYMOUS_ID = "anonymous_id"
        const val TOKEN = "customer_token"
        const val CUSTOMER_INFO = "customer_info"
    }
}
