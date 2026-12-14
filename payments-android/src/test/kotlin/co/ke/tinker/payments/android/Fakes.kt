package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.json.JSONObject
import java.io.IOException

internal fun fixture(name: String): String = object {}.javaClass.getResource("/$name")!!.readText()

internal class FakeTransport : HttpTransport {
    val requests = mutableListOf<HttpRequest>()
    var offline = false
    private val routes = mutableMapOf<String, ArrayDeque<HttpResponse>>()

    var gate: CompletableDeferred<Unit>? = null
    var date: Long? = null

    fun on(route: String, status: Int, body: String, retryAfter: Long? = null) {
        routes[route] = ArrayDeque(listOf(HttpResponse(status, body, retryAfter)))
    }

    fun then(route: String, status: Int, body: String, retryAfter: Long? = null) {
        routes.getValue(route).addLast(HttpResponse(status, body, retryAfter))
    }

    fun requestsTo(route: String) = requests.filter { "${it.method} ${it.url.substringAfter("/v1/")}" == route }

    fun bodyOf(route: String, index: Int = 0) = JSONObject(requestsTo(route)[index].body!!)

    override suspend fun execute(request: HttpRequest): HttpResponse {
        requests += request
        if (offline) throw IOException("offline")
        val key = "${request.method} ${request.url.substringAfter("/v1/")}"
        val queue = routes[key] ?: error("No route for $key")
        val response = if (queue.size > 1) queue.removeFirst() else queue.first()
        if (response.status == -1) throw IOException("connection lost")
        gate?.await()
        return HttpResponse(response.status, response.body, response.retryAfter, date)
    }
}

internal class MemoryStore : KeyValueStore {
    val values = mutableMapOf<String, String?>()
    override fun get(key: String) = values[key]
    override fun put(key: String, value: String?) {
        values[key] = value
    }
}

internal class FakeBilling : BillingGateway {
    override var onPurchasesUpdated: (PurchaseUpdate) -> Unit = {}
    override var onConnected: () -> Unit = {}

    class Launch(val product: StoreProduct, val offerToken: String?, val accountId: String, val replacement: Replacement?)

    var started = false
    var available: Map<String, StoreProduct> = emptyMap()
    var unavailableCode: Int? = null
    var queryFailureCode: Int? = null
    var owned: List<StorePurchase> = emptyList()
    var launchCode = BillingResponseCode.OK
    var outcome: PurchaseUpdate = PurchaseUpdate(BillingResponseCode.USER_CANCELED, emptyList())
    var preceding: List<PurchaseUpdate> = emptyList()
    val launches = mutableListOf<Launch>()
    val queriedIds = mutableListOf<Pair<List<String>, List<String>>>()

    var stopped = false
    var respond = true
    var duringLaunch: (() -> Unit)? = null

    override fun start() {
        started = true
        onConnected()
    }

    override fun stop() {
        stopped = true
    }

    override suspend fun products(subscriptionIds: List<String>, oneTimeIds: List<String>): Map<String, StoreProduct> {
        unavailableCode?.let { throw BillingUnavailableError(it) }
        queryFailureCode?.let { throw ProductQueryError(it) }
        queriedIds += subscriptionIds to oneTimeIds
        return available.filterKeys { it in subscriptionIds || it in oneTimeIds }
    }

    override suspend fun launch(activity: Activity, product: StoreProduct, offerToken: String?, accountId: String, replacement: Replacement?): Int {
        launches += Launch(product, offerToken, accountId, replacement)
        if (launchCode == BillingResponseCode.OK && respond) {
            duringLaunch?.invoke()
            preceding.forEach(onPurchasesUpdated)
            onPurchasesUpdated(outcome)
        }
        return launchCode
    }

    override suspend fun purchases(): List<StorePurchase> {
        unavailableCode?.let { throw BillingUnavailableError(it) }
        return owned
    }
}

internal fun purchase(token: String, productId: String, state: Int = Purchase.PurchaseState.PURCHASED, acknowledged: Boolean = false) =
    StorePurchase(token, listOf(productId), state, acknowledged)

internal val monthlyOffer = Offer("monthly", null, "token-monthly", "KES 50.00")
internal val annualOffer = Offer("annual", null, "token-annual", "KES 500.00")
internal val promoOffer = Offer("monthly", "intro", "token-promo", "KES 0.00")

internal fun playCatalog() = mapOf(
    "pro" to StoreProduct(null, listOf(promoOffer, monthlyOffer, annualOffer)),
    "coins_100" to StoreProduct(null, listOf(Offer(null, null, "token-coins", "KES 20.00"))),
)

internal class FakeSession : PageSession {
    override val returned = CompletableDeferred<Unit>()
    var finished = 0
    override fun finish() {
        finished++
    }
}

internal class FakePage : PaymentPage {
    val opened = mutableListOf<String>()
    val session = FakeSession()
    override fun open(activity: Activity, url: String): PageSession {
        opened += url
        return session
    }
}

internal class FakeWallet : WalletGateway {
    override val appName = "Sample App"
    var ready = true
    var readyFails = false
    var paymentData: String? = null
    var failure: WalletFailure? = null
    var gate: CompletableDeferred<Unit>? = null
    val requests = mutableListOf<String>()
    val environments = mutableListOf<Boolean>()

    override suspend fun isReady(test: Boolean, request: String): Boolean {
        if (readyFails) error("no play services")
        return ready
    }

    override suspend fun load(activity: Activity, test: Boolean, request: String): String? {
        requests += request
        environments += test
        gate?.await()
        failure?.let { throw it }
        return paymentData
    }
}

internal class FakeTestStore : TestStoreDialog {
    var choice = TestChoice.PURCHASE
    var gate: CompletableDeferred<Unit>? = null
    val asked = mutableListOf<Pair<String, String>>()
    override suspend fun ask(activity: Activity, productName: String, price: String): TestChoice {
        asked += productName to price
        gate?.await()
        return choice
    }
}

internal class FakePaywall : PaywallScreen {
    val shown = mutableListOf<PaywallModel>()
    val model get() = shown.last()

    override fun show(activity: Activity, model: PaywallModel) {
        model.activity = activity
        shown += model
    }
}

internal class Harness(
    scope: CoroutineScope,
    val updates: MutableSharedFlow<CustomerInfo> = MutableSharedFlow(replay = 1),
    key: String = "pk_live_abc",
) {
    val transport = FakeTransport()
    val billing = FakeBilling()
    val page = FakePage()
    val wallet = FakeWallet()
    val testStore = FakeTestStore()
    val paywall = FakePaywall()
    val store = MemoryStore()
    val logs = mutableListOf<String>()
    val errors = mutableListOf<String>()
    val core = TinkerCore(key, null, "0.2.0", transport, billing, page, wallet, testStore, store, scope, paywall, updates, { errors += it }) { logs += it }

    init {
        transport.on("GET client/customer", 200, fixture("customer_anonymous.json"))
        transport.on("GET client/offerings", 200, fixture("offerings.json"))
        transport.on("POST client/purchases", 200, fixture("customer_pro.json"))
        transport.on("POST client/purchases/restore", 200, fixture("customer_pro.json"))
        transport.on("POST client/store_products", 200, fixture("received.json"))
    }
}

internal fun TestScope.eagerScope() = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
