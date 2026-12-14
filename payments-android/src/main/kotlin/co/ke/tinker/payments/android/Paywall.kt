package co.ke.tinker.payments.android

import android.app.Activity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** What [Tinker.presentPaywall] ended with. Errors are thrown as [TinkerError]. */
sealed interface PaywallResult {
    data class Purchased(val customerInfo: CustomerInfo) : PaywallResult

    /** A restore found an entitlement that the offering's products grant. */
    data class Restored(val customerInfo: CustomerInfo) : PaywallResult

    /** The customer closed the paywall without buying. */
    data object Dismissed : PaywallResult
}

internal data class PaywallRow(val id: String, val name: String, val price: String, val period: String)

internal sealed interface PaywallState {
    data object Idle : PaywallState
    data class Purchasing(val id: String) : PaywallState
    data object Restoring : PaywallState
    data class Failed(val message: String) : PaywallState
    data class Closed(val result: PaywallResult) : PaywallState
}

internal interface PaywallScreen {
    fun show(activity: Activity, model: PaywallModel)
}

internal class PaywallModel(
    offering: Offering,
    private val scope: CoroutineScope,
    private val purchase: suspend (Activity, Package) -> PurchaseResult,
    private val restorer: suspend () -> CustomerInfo,
) {
    val name = offering.displayName
    val title = offering.metadata.text("title")
    val subtitle = offering.metadata.text("subtitle")
    private val packages = offering.packages.filter { it.isAvailable }
    val rows = packages.map { PaywallRow(it.identifier, it.product.name, it.formattedPrice.orEmpty(), it.periodDescription()) }
    val result = CompletableDeferred<PaywallResult>()
    private val granting = offering.packages.flatMap { pkg ->
        listOf(pkg.product.id) + pkg.product.storeProductIds.values.flatMap { listOf(it, it.substringBefore(':')) }
    }.toSet()

    @Volatile
    var state: PaywallState = PaywallState.Idle
        private set

    @Volatile
    var onChange: (() -> Unit)? = null

    @Volatile
    var activity: Activity? = null

    val isBusy get() = state is PaywallState.Purchasing || state is PaywallState.Restoring

    fun buy(id: String) {
        val pkg = packages.firstOrNull { it.identifier == id } ?: return
        if (!move(PaywallState.Purchasing(id)) { !isBusy }) return
        scope.launch {
            settle {
                val screen = activity ?: return@settle PaywallState.Failed("The paywall is not on screen.")
                when (val outcome = purchase(screen, pkg)) {
                    is PurchaseResult.Success -> PaywallState.Closed(PaywallResult.Purchased(outcome.customerInfo))
                    PurchaseResult.UserCancelled -> PaywallState.Idle
                    PurchaseResult.Pending -> PaywallState.Failed("Your purchase is waiting for approval. It will unlock once it is approved.")
                }
            }
        }
    }

    fun restore() {
        if (!move(PaywallState.Restoring) { !isBusy }) return
        scope.launch {
            settle {
                val info = restorer()
                if (info.entitlements.active.values.any { it.productIdentifier in granting }) {
                    PaywallState.Closed(PaywallResult.Restored(info))
                } else {
                    PaywallState.Failed("No purchases to restore were found.")
                }
            }
        }
    }

    fun dismiss() {
        move(PaywallState.Closed(PaywallResult.Dismissed)) { true }
    }

    private suspend fun settle(work: suspend () -> PaywallState) {
        val next = try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PaywallState.Failed(e.message ?: e.toString())
        }
        move(next) { true }
    }

    @Synchronized
    private fun move(next: PaywallState, allowed: () -> Boolean): Boolean {
        if (state is PaywallState.Closed || !allowed()) return false
        state = next
        if (next is PaywallState.Closed) result.complete(next.result)
        onChange?.invoke()
        return true
    }
}

private fun Map<String, Any?>?.text(key: String) = (this?.get(key) as? String)?.takeIf { it.isNotEmpty() }

private val ACCESS_PERIOD = Regex("^P(?:(\\d+)([DW])|T(\\d+)(H))$")

internal fun Package.periodDescription(): String {
    if (billingPeriod != null) {
        val words = mapOf("weekly" to "week", "monthly" to "month", "quarterly" to "quarter", "semi-annual" to "6 months", "annual" to "year")
        return "per " + (words[billingPeriod] ?: billingPeriod)
    }
    if (product.accessPeriod == null && product.productType == "consumable") return ""
    val match = product.accessPeriod?.let { ACCESS_PERIOD.matchEntire(it) } ?: return "Lifetime access"
    val (days, dayUnit, hours, hourUnit) = match.destructured
    val count = days.ifEmpty { hours }
    val unit = mapOf("D" to "day", "W" to "week", "H" to "hour")[dayUnit.ifEmpty { hourUnit }]
    return "Access for $count $unit" + if (count == "1") "" else "s"
}
