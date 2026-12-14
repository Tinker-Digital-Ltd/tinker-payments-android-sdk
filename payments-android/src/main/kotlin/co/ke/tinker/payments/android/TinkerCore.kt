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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Currency
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    private val backup = File(file.path + ".bak")
    private val fromFile = runCatching { JSONObject(file.readText()) }.getOrNull()
    private val values = fromFile ?: runCatching { JSONObject(backup.readText()) }.getOrNull() ?: JSONObject()
    private var fileIsGood = fromFile != null || !file.exists()

    @Synchronized
    override fun get(key: String): String? = values.optString(key).ifEmpty { null }

    @Synchronized
    override fun put(key: String, value: String?) {
        if (value == null) values.remove(key) else values.put(key, value)
        runCatching {
            val temp = File(file.path + ".tmp")
            temp.writeText(values.toString())
            if (fileIsGood && file.exists()) file.renameTo(backup)
            fileIsGood = temp.renameTo(file)
            if (value == null && fileIsGood) backup.writeText(values.toString())
        }
    }
}

private class Parked(val purchase: StorePurchase, val offeringId: String?, val productId: String?)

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
    private val paywall: PaywallScreen,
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
    private val sheets = Sheets()
    val pay = TinkerPay(api, identity, page, wallet, transport, testMode, ::customerInfo, ::load, sheets)
    private val parked = ConcurrentHashMap<String, Parked>()

    @Volatile
    internal var now: () -> Long = { System.currentTimeMillis() }
    private val epoch = AtomicInteger()
    private val syncing = AtomicBoolean()
    private val unposted = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val purchaseLock = Mutex()
    @Volatile
    private var inFlight: Checkout? = null
    private val latest = ConcurrentHashMap<String, StorePurchase>()
    private val sent = ConcurrentHashMap<String, Int>()
    private val postLock = Mutex()
    private val reported = mutableSetOf<Pair<List<String>, List<String>>>()
    @Volatile
    private var cached: CustomerInfo? = null
    @Volatile
    private var lastOfferings: CustomerOfferings? = null

    init {
        billing.onPurchasesUpdated = ::handleUpdate
        billing.onConnected = { resync() }
    }

    fun start() = billing.start()

    fun resync() {
        if (!syncing.compareAndSet(false, true)) return
        scope.launch {
            try {
                syncUnacknowledged { billing.purchases() }
            } finally {
                syncing.set(false)
            }
        }
    }

    fun close() {
        inFlight?.result?.complete(PurchaseUpdate(BillingResponseCode.SERVICE_DISCONNECTED, emptyList()))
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
        val mine = epoch.incrementAndGet()
        sent.clear()
        lastOfferings = null
        pay.forgetAttempts()
        return try {
            load("POST", "client/login", JSONObject(), login = true).also {
                store.put(TOKEN, identity.token)
                resendParked()
            }
        } catch (e: Throwable) {
            if (epoch.get() == mine) {
                epoch.incrementAndGet()
                identity.token = previousToken
                identity.tokenProvider = previousProvider
                store.put(TOKEN, previousToken)
            }
            resync()
            throw e
        }
    }

    fun logOut() {
        epoch.incrementAndGet()
        sent.clear()
        lastOfferings = null
        pay.forgetAttempts()
        identity.token = null
        identity.tokenProvider = null
        identity.anonymousId = newAnonymousId()
        store.put(TOKEN, null)
        store.put(ANONYMOUS_ID, identity.anonymousId)
        store.put(CUSTOMER_INFO, null)
        cached = null
        updates.resetReplayCache()
        resendParked()
    }

    private fun resendParked() {
        val items = parked.values.toList()
        parked.clear()
        items.forEach {
            scope.launch {
                val started = epoch.get()
                if (!tryPost(it.purchase, it.offeringId, it.productId)) retryLater(it.purchase, it.offeringId, it.productId, started)
            }
        }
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
        val dates = listOfNotNull(status.expirationDate, status.gracePeriodExpirationDate).map(::epochMillis)
        val now = maxOf(now(), store.get(SERVER_TIME)?.toLongOrNull() ?: 0L)
        store.put(SERVER_TIME, now.toString())
        val provable = null !in dates && dates.filterNotNull().let { it.isEmpty() || it.max() > now }
        return if (status.isActive && provable) status else status.copy(isActive = false, willRenew = false)
    }

    private fun epochMillis(iso: String): Long? = runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(iso.take(19))?.time
    }.getOrNull()

    suspend fun presentPaywall(activity: Activity, offering: String?): PaywallResult = sheets.exclusively(activity) {
        val all = offerings()
        val chosen = (if (offering == null) all.current else all.offerings.firstOrNull { it.identifier == offering })
            ?: throw offeringUnavailable(offering?.let { "There is no offering \"$it\"." } ?: "There is no current offering.")
        val job = currentCoroutineContext()
        val scope = CoroutineScope(job + SupervisorJob(job[Job]))
        val model = PaywallModel(
            chosen, scope,
            purchase = { screen, pkg -> purchase(screen, pkg, null, ReplacementMode.WITH_TIME_PRORATION, inPaywall = true) },
            restorer = ::restorePurchases,
        )
        try {
            if (model.rows.isEmpty()) throw offeringUnavailable("Offering \"${chosen.identifier}\" has no package that can be bought.")
            paywall.show(activity, model)
            model.result.await()
        } finally {
            model.dismiss()
            scope.cancel()
        }
    }

    suspend fun setAttributes(attributes: Map<String, String?>): CustomerInfo {
        val body = JSONObject().put("attributes", JSONObject().apply { attributes.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        return load("POST", "client/attributes", body)
    }

    suspend fun offerings(): CustomerOfferings {
        val started = epoch.get()
        val raw = parseOfferings(api.call("GET", "client/offerings"))
        val products = raw.offerings.flatMap { it.packages }.map { it.product }.filter { it.playProductId != null }.distinctBy { it.playProductId }
        val subscriptionIds = products.filter { it.isSubscription }.map { parsePlayId(it).first }.distinct()
        val oneTimeIds = products.filterNot { it.isSubscription }.map { it.playProductId!! }.distinct()
        var testStoreOpen = testMode
        val play = try {
            billing.products(subscriptionIds, oneTimeIds)
        } catch (e: BillingUnavailableError) {
            logError("Play products not loaded: ${e.message}")
            null
        } catch (e: ProductQueryError) {
            logError("Play products not loaded: ${e.message}")
            testStoreOpen = false
            null
        }
        val offerings = raw.offerings.map { offering ->
            Offering(
                offering.identifier,
                offering.displayName,
                offering.metadata,
                offering.packages.map { toPackage(offering.identifier, it, play, testStoreOpen) },
            )
        }
        if (play != null) reportProducts(offerings.flatMap { it.packages })
        return CustomerOfferings(raw.currentId, offerings, raw.experiment).also { if (started == epoch.get()) lastOfferings = it }
    }

    suspend fun packageFor(offering: String, identifier: String): Package {
        fun find(offerings: CustomerOfferings?) =
            offerings?.offerings?.firstOrNull { it.identifier == offering }?.packages?.firstOrNull { it.identifier == identifier }
        return find(lastOfferings) ?: find(offerings()) ?: throw PackageNotFoundError(offering, identifier)
    }

    private fun toPackage(offeringId: String, pkg: RawPackage, play: Map<String, StoreProduct>?, testStoreOpen: Boolean): Package {
        val product = pkg.product
        val storeProduct = product.playProductId?.let { play?.get(parsePlayId(product).first) }
        val offer = storeProduct?.let { pickOffer(it.offers, parsePlayId(product).second) }
        if (testStoreOpen && storeProduct == null) {
            val price = testStorePrice(pkg.price ?: product.price, pkg.currency ?: product.currency)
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
        if (found.isEmpty() && missing.isEmpty() || !synchronized(reported) { reported.add(found to missing) }) return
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

    suspend fun purchase(activity: Activity, pkg: Package, replacing: Package?, mode: ReplacementMode, inPaywall: Boolean = false): PurchaseResult {
        val playId = pkg.product.playProductId
        val storeProduct = pkg.storeProduct
        if (pkg.isTestStore && testMode) return testPurchase(activity, pkg, inPaywall)
        if (playId == null || storeProduct == null || !pkg.isAvailable) throw ProductUnavailableError(playId ?: pkg.product.id)
        activity.requireShowing()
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
            val checkout = Checkout(sku, update, replacement?.oldPurchaseToken, if (deferred) parsePlayId(replacing!!.product).first else null, pkg.offeringIdentifier, playId)
            inFlight = checkout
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
                val purchase = checkout.pick(result)
                    ?: if (deferred) return@withLock PurchaseResult.Pending else throw BillingUnavailableError(BillingResponseCode.ERROR)
                val started = epoch.get()
                val info = try {
                    post(purchase, pkg.offeringIdentifier, playId)
                } catch (e: Exception) {
                    if (isIdentityBound(e)) {
                        parked[purchase.token] = Parked(purchase, pkg.offeringIdentifier, playId)
                    } else if (!isPermanent(e)) {
                        unposted += purchase.token
                        retryLater(purchase, pkg.offeringIdentifier, playId, started)
                    }
                    throw e
                }
                unposted -= purchase.token
                if (purchase.isPending || deferred) PurchaseResult.Pending else PurchaseResult.Success(info)
            } finally {
                inFlight = null
            }
        }
    }

    private suspend fun testPurchase(activity: Activity, pkg: Package, inPaywall: Boolean): PurchaseResult {
        log("Test store used for ${pkg.product.id}")
        val ask: suspend () -> TestChoice = { testStore.ask(activity, pkg.product.name, pkg.formattedPrice.orEmpty()) }
        return when (if (inPaywall) ask() else sheets.exclusively(activity, ask)) {
            TestChoice.CANCEL -> PurchaseResult.UserCancelled
            TestChoice.FAIL -> throw BillingUnavailableError(
                BillingResponseCode.ERROR,
                "The test purchase of ${pkg.product.name} was failed on purpose in the Tinker test store.",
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
        for (chunk in owned.flatMap { purchase -> purchase.productIds.map { purchase.token to it } }.chunked(RESTORE_CHUNK)) {
            val entries = JSONArray()
            chunk.forEach { (token, productId) ->
                entries.put(JSONObject().put("purchase_token", token).put("store_product_id", productId))
            }
            info = load("POST", "client/purchases/restore", JSONObject().put("store", STORE).put("purchases", entries))
        }
        return info!!
    }

    private fun handleUpdate(update: PurchaseUpdate) {
        val ok = update.responseCode == BillingResponseCode.OK
        if (ok) update.purchases.forEach(::remember)
        val checkout = inFlight?.takeIf { !it.result.isCompleted }
        val ours = checkout != null && (!ok || checkout.owns(update))
        val taken = if (ours && ok) checkout?.pick(update)?.also { checkout.token = it.token } else null
        if (ours) checkout?.result?.complete(update)
        if (!ok) return
        val rest = update.purchases.filter { it !== taken }
        if (rest.isNotEmpty()) scope.launch { rest.forEach { postQuietly(it) } }
    }

    private suspend fun syncUnacknowledged(purchases: suspend () -> List<StorePurchase>) {
        try {
            val busy = inFlight?.takeIf { !it.result.isCompleted }?.sku
            purchases().filter { !it.isAcknowledged && (busy == null || busy !in it.productIds) }.forEach { postQuietly(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("Unacknowledged purchase sync failed: ${e.message}")
        }
    }

    private suspend fun postQuietly(purchase: StorePurchase) {
        if (!purchase.isPurchased && !purchase.isPending) return
        val started = epoch.get()
        val checkout = inFlight?.takeIf { it.token == purchase.token }
        if (tryPost(purchase, checkout?.offeringId, checkout?.playId)) return
        retryLater(purchase, checkout?.offeringId, checkout?.playId, started)
    }

    private fun retryLater(purchase: StorePurchase, offeringId: String?, productId: String?, started: Int) {
        scope.launch {
            for (wait in POST_RETRY_MS) {
                delay(wait)
                if (started != epoch.get() || tryPost(purchase, offeringId, productId)) return@launch
            }
        }
    }

    private suspend fun tryPost(purchase: StorePurchase, offeringId: String?, productId: String?): Boolean = try {
        post(purchase, offeringId, productId)
        unposted -= purchase.token
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (isIdentityBound(e)) {
            logError("A purchase belongs to another customer; it is sent again after the next sign-in or launch: ${e.message}")
            parked[purchase.token] = Parked(purchase, offeringId, productId)
            unposted -= purchase.token
            true
        } else if (isPermanent(e)) {
            logError("Posting purchase failed for good: ${e.message}")
            unposted -= purchase.token
            true
        } else {
            unposted += purchase.token
            logError("Posting purchase failed, will retry: ${e.message}")
            false
        }
    }

    private fun isIdentityBound(e: Exception) = e is ApiError && e.code in IDENTITY_BOUND

    private fun isPermanent(e: Exception) = e is ApiError && e.httpStatus in 400..499 && e.httpStatus != 429 && e.httpStatus != 408

    private suspend fun post(posted: StorePurchase, offeringId: String?, productId: String?): CustomerInfo = postLock.withLock {
        val purchase = remember(posted)
        if (sent[purchase.token] == purchase.state) return@withLock customerInfo()
        val ids = if (productId == null) purchase.productIds else listOf(productId) + purchase.productIds.filter { it != splitPlayId(productId).first }
        ids.map { postPurchase(purchase.token, it, offeringId.takeIf { _ -> it == productId }) }.last().also { sent[purchase.token] = purchase.state }
    }

    private fun remember(purchase: StorePurchase): StorePurchase = synchronized(latest) {
        val known = latest[purchase.token]
        if (known?.isPurchased == true && purchase.isPending) known else purchase.also { latest[it.token] = it }
    }

    private suspend fun postPurchase(token: String, productId: String, offeringId: String?): CustomerInfo {
        val body = JSONObject().put("store", STORE).put("purchase_token", token).put("store_product_id", productId)
        offeringId?.let { body.put("presented_offering_id", it) }
        return load("POST", "client/purchases", body)
    }

    private fun cachedInfo(): CustomerInfo? =
        cached ?: store.get(CUSTOMER_INFO)?.let { runCatching { parseCustomerInfo(JSONObject(it)) }.getOrNull() }?.also { cached = it }

    private suspend fun load(method: String, path: String, body: JSONObject? = null, login: Boolean = false): CustomerInfo {
        val started = epoch.get()
        val reply = api.execute(method, path, body, login)
        val info = parseCustomerInfo(reply.data)
        if (started != epoch.get()) return info
        cached = info
        store.put(CUSTOMER_INFO, reply.data.toString())
        reply.serverDate?.let { store.put(SERVER_TIME, maxOf(it, store.get(SERVER_TIME)?.toLongOrNull() ?: 0L).toString()) }
        updates.tryEmit(info)
        if (path != "client/purchases" && unposted.isNotEmpty()) resync()
        return info
    }

    private fun newAnonymousId() = "\$anonymous:" + UUID.randomUUID().toString().lowercase()

    private fun parsePlayId(product: Product): Pair<String, String?> {
        val id = product.playProductId!!
        return if (product.isSubscription) splitPlayId(id) else id to null
    }

    private class Checkout(
        val sku: String,
        val result: CompletableDeferred<PurchaseUpdate>,
        val oldToken: String?,
        val deferredFrom: String?,
        val offeringId: String?,
        val playId: String,
    ) {
        @Volatile var token: String? = null

        fun pick(update: PurchaseUpdate) = update.purchases.firstOrNull { sku in it.productIds && it.token != oldToken && (it.isPurchased || it.isPending) }

        fun owns(update: PurchaseUpdate) = deferredFrom != null && update.purchases.isEmpty() ||
            update.purchases.any { it.token != oldToken && (sku in it.productIds || deferredFrom != null && deferredFrom in it.productIds) }
    }

    private companion object {
        const val STORE = "PLAY_STORE"
        const val RESTORE_CHUNK = 100
        val IDENTITY_BOUND = setOf("ACCOUNT_TOKEN_MISMATCH", "TRANSACTION_ALREADY_CLAIMED", "RECEIPT_ALREADY_IN_USE")
        val POST_RETRY_MS = listOf(5_000L, 30_000L, 300_000L)
        const val ANONYMOUS_ID = "anonymous_id"
        const val TOKEN = "customer_token"
        const val CUSTOMER_INFO = "customer_info"
        const val SERVER_TIME = "server_time"
    }
}

internal fun testStorePrice(price: Double, currency: String, locale: Locale = Locale.getDefault()): String = runCatching {
    NumberFormat.getCurrencyInstance(locale).apply {
        this.currency = Currency.getInstance(currency.uppercase())
        minimumFractionDigits = minorUnits(currency)
        maximumFractionDigits = minorUnits(currency)
    }.format(price)
}.getOrElse { String.format(Locale.ROOT, "%s %.2f", currency, price) }
