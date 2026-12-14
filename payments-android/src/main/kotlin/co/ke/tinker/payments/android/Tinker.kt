package co.ke.tinker.payments.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.atomic.AtomicBoolean
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.ApplicationInfo
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.io.File

/**
 * Tinker Payments for Google Play Billing.
 *
 * ```
 * Tinker.configure(this, "pk_test_...")
 * val offerings = Tinker.offerings()
 * val result = Tinker.purchase(activity, offerings.current!!.packages.first())
 * if (Tinker.isEntitled("pro")) unlock()
 * ```
 */
object Tinker {
    private val updates = MutableSharedFlow<CustomerInfo>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val configuration = Configuration(updates)

    private val hooked = AtomicBoolean()

    private fun core() = configuration.core()

    /**
     * Call once at app start, in `Application.onCreate` or later. Creates an anonymous customer on first run, connects
     * to Google Play, reports purchases not acknowledged yet and starts listening for purchases.
     *
     * Calling it again with the same key, base URL and log level does nothing. A different key reconfigures with a separate identity;
     * a different base URL, paywall URL or log level rebuilds the SDK for the same customer.
     * A key that does not start with `pk_` does not throw: every later call fails with [NotConfiguredError].
     *
     * @param baseUrl overrides the API address, for example `http://10.0.2.2:8080` for a backend on the host of an emulator.
     * @param paywallBaseUrl overrides the site that hosts the paywall (default `https://tinkerpayments.com`), for example `http://10.0.2.2:3000`.
     * @param logLevel defaults to [LogLevel.DEBUG] in debuggable builds and [LogLevel.OFF] otherwise.
     */
    fun configure(context: Context, publicKey: String, baseUrl: String? = null, logLevel: LogLevel? = null, paywallBaseUrl: String? = null) {
        val app = context.applicationContext
        val debuggable = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val level = logLevel ?: if (debuggable) LogLevel.DEBUG else LogLevel.OFF
        val logError: (String) -> Unit = if (level != LogLevel.OFF) { message -> Log.e("Tinker", message) } else { _ -> }
        if (hooked.compareAndSet(false, true)) (app as? Application)?.registerActivityLifecycleCallbacks(Foreground { configuration.resync() })
        configuration.configure(publicKey, logError, baseUrl, level, paywallBaseUrl) {
            val log: (String) -> Unit = if (level == LogLevel.DEBUG) { message -> Log.d("Tinker", message) } else { _ -> }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val name = "tinker_payments_$publicKey"
            val store = FileStore(File(app.noBackupFilesDir, "$name.json"))
            val old = app.getSharedPreferences(name, Context.MODE_PRIVATE)
            if (old.all.isNotEmpty()) {
                old.all.forEach { (key, value) -> if (store.get(key) == null) store.put(key, value as? String) }
                old.edit().clear().apply()
            }
            TinkerCore(
                publicKey, baseUrl, BuildConfig.SDK_VERSION, UrlConnectionTransport(), PlayBillingGateway(app, scope, log), CustomTabPage(), GooglePayWallet(app), AlertTestStoreDialog(),
                store, scope, paywallBaseUrl, updates, logError, log,
            )
        }
    }

    /**
     * Identifies the customer with a token your server issued and merges the anonymous customer into it.
     * Call it again at each app start, because tokens expire. Call [logOut] before logging in another customer.
     */
    suspend fun logIn(customerToken: String): CustomerInfo = core().logIn(customerToken)

    /**
     * Like [logIn] with a token, but [tokenProvider] is called again, once, when Tinker answers 401 for the
     * identified customer; the request is then retried once.
     */
    suspend fun logIn(tokenProvider: suspend () -> String): CustomerInfo = core().logIn(tokenProvider)

    /** Forgets the token and starts a new anonymous customer. */
    fun logOut() = core().logOut()

    /** The customer's info from Tinker; the last known value when offline. */
    suspend fun customerInfo(): CustomerInfo = core().customerInfo()

    suspend fun entitlement(identifier: String): EntitlementStatus = core().entitlement(identifier)

    suspend fun isEntitled(identifier: String): Boolean = core().isEntitled(identifier)

    /** The offerings with Play's price for each package. A package Play did not return has `isAvailable == false`, except with a `pk_test_` key, where it
     * is available through the test store. */
    suspend fun offerings(): CustomerOfferings = core().offerings()

    /** Sets customer attributes; a null value removes the attribute. */
    suspend fun setAttributes(attributes: Map<String, String?>): CustomerInfo = core().setAttributes(attributes)

    /**
     * Opens the Play purchase sheet for [pkg] and reports the purchase to Tinker, which verifies and acknowledges it.
     * @param replacing the package the customer owns now, to switch plans.
     */
    suspend fun purchase(
        activity: Activity,
        pkg: Package,
        replacing: Package? = null,
        replacementMode: ReplacementMode = ReplacementMode.WITH_TIME_PRORATION,
    ): PurchaseResult = core().purchase(activity, pkg, replacing, replacementMode)

    /** The Tinker Pay methods, optionally for a [currency] (ISO 4217) and [country] (ISO 3166 alpha-2). Needs [logIn]. `google_pay` is listed only when the device can pay with it; `apple_pay` is always left out. */
    suspend fun paymentMethods(currency: String? = null, country: String? = null): List<PaymentMethod> =
        core().pay.paymentMethods(currency, country)

    /**
     * Pays for [pkg] through Tinker Pay with one of [paymentMethods]; needs [logIn]. For `redirect` methods it opens
     * the payment page in a Custom Tab, for `await_customer` methods (mobile money) the customer confirms on their phone,
     * for `google_pay` it shows Google Pay's sheet (no setup in your code) and confirms the card with Stripe.
     * Digital goods in the app are sold with [purchase] instead.
     */
    suspend fun pay(activity: Activity, pkg: Package, method: PaymentMethod, details: PaymentDetails = PaymentDetails()): PaymentResult =
        core().pay.pay(activity, packageTarget(pkg), method, details)

    /** Like [pay], for a Tinker product ID. */
    suspend fun pay(activity: Activity, productId: String, method: PaymentMethod, details: PaymentDetails = PaymentDetails()): PaymentResult =
        core().pay.pay(activity, productTarget(productId), method, details)

    /** Cancels a Tinker-billed subscription at the period end. A Play subscription answers `STORE_BILLED_SUBSCRIPTION`: use [showManageSubscriptions]. */
    suspend fun cancelSubscription(subscriptionId: String): CustomerInfo = core().pay.cancelSubscription(subscriptionId)

    /** Opens Play's subscription management, for [pkg]'s subscription when given. */
    fun showManageSubscriptions(activity: Activity, pkg: Package? = null) {
        activity.requireShowing()
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(manageSubscriptionsUrl(pkg, activity.packageName))))
    }

    /**
     * Opens Tinker's hosted paywall for [offering] (the current offering when null) in a Custom Tab and returns the refreshed
     * customer info when the customer comes back to the app. Needs [logIn]: the page identifies the customer by the token.
     * [returnUrl] defaults to Tinker's own return page; pass an `https` URL of yours (for example an app link) to land in your app.
     * Purchases on the hosted paywall are paid through Tinker Pay.
     */
    suspend fun presentPaywall(activity: Activity, offering: String? = null, returnUrl: String? = null): CustomerInfo =
        core().presentPaywall(activity, offering, returnUrl)

    /** Sends the purchases Play lists for the Google account to Tinker. */
    suspend fun restorePurchases(): CustomerInfo = core().restorePurchases()

    /** Emits whenever the customer's info changes, including purchases made outside [purchase]. */
    val customerInfoUpdates: Flow<CustomerInfo> get() = updates

    /** The package of an offering, from the last loaded offerings or loading them. Throws [PackageNotFoundError]. */
    suspend fun packageFor(offering: String, identifier: String): Package = core().packageFor(offering, identifier)
}

internal fun manageSubscriptionsUrl(pkg: Package?, packageName: String): String {
    val sku = pkg?.product?.playProductId?.takeIf { pkg.product.isSubscription }?.let { splitPlayId(it).first }
    return "https://play.google.com/store/account/subscriptions?package=$packageName" + (sku?.let { "&sku=$it" } ?: "")
}

internal class Foreground(private val onForeground: () -> Unit) : Application.ActivityLifecycleCallbacks {
    private var started = 0

    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0) onForeground()
    }

    override fun onActivityStopped(activity: Activity) {
        if (started > 0) started--
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

internal class Configuration(private val updates: MutableSharedFlow<CustomerInfo>) {
    @Volatile
    private var core: TinkerCore? = null
    private var settings: List<Any?>? = null

    @Volatile
    private var error: String? = null

    fun resync() {
        core?.resync()
    }

    fun core(): TinkerCore = core ?: throw NotConfiguredError(error ?: "Tinker is not configured. Call Tinker.configure(context, publicKey) at app start.")

    @Synchronized
    fun configure(publicKey: String, logError: (String) -> Unit, baseUrl: String? = null, level: LogLevel = LogLevel.OFF, paywallBaseUrl: String? = null, create: () -> TinkerCore) {
        val next = listOf(publicKey, baseUrl, level, paywallBaseUrl)
        if (next == settings && core != null) return
        core?.close()
        core = null
        if (settings?.first() != publicKey) updates.resetReplayCache()
        settings = null
        if (!publicKey.startsWith("pk_")) {
            error = "The Tinker public key is invalid. A valid key starts with pk_test_ or pk_live_ and is shown in the Tinker dashboard."
            logError(error!!)
            return
        }
        error = null
        core = create().also { it.start() }
        settings = next
    }
}
