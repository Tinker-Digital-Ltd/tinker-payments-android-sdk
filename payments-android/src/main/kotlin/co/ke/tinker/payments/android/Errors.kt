package co.ke.tinker.payments.android

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode as Code

/** Base of every error the SDK throws. User cancellation and pending purchases are results, not errors. */
sealed class TinkerError(message: String, cause: Throwable? = null) : Exception(message, cause)

/** [Tinker.configure] has not been called, or was called with an invalid public key. */
class NotConfiguredError(message: String = "Tinker is not configured. Call Tinker.configure(context, publicKey) at app start.") :
    TinkerError(message)

/** No package has this identifier in this offering. */
class PackageNotFoundError(val offering: String, val identifier: String) :
    TinkerError("No package '$identifier' in offering '$offering'. Check the identifiers of the offering in the Tinker dashboard.")

/** The request did not reach Tinker (offline, DNS, timeout). Safe to retry. */
class NetworkError(cause: Throwable) : TinkerError("Failed to communicate with Tinker API: ${cause.message}", cause)

/**
 * Tinker answered with an error. [code] is the backend error code, for example `STORE_PRODUCT_NOT_FOUND`. The message says
 * what to do for known codes and ends with the HTTP status, [code] and [requestId]; quote it to support.
 * [retryAfter] is the `Retry-After` header in seconds.
 */
class ApiError(
    val httpStatus: Int,
    val code: String?,
    message: String,
    val requestId: String? = null,
    val retryAfter: Long? = null,
) : TinkerError(describe(httpStatus, code, message, requestId))

internal const val PRESENTATION_IN_PROGRESS = "PRESENTATION_IN_PROGRESS"

internal fun presentationInProgress() =
    ApiError(0, PRESENTATION_IN_PROGRESS, "Another Tinker sheet is already showing. Wait for it to close before opening another.")

internal fun offeringUnavailable(message: String) = ApiError(0, "OFFERING_UNAVAILABLE", message)

internal fun Activity.requireShowing() {
    if (isFinishing || isDestroyed) {
        throw ApiError(0, "PRESENTATION_UNAVAILABLE", "The Activity is finishing or destroyed, so there is nowhere to show a Tinker sheet. Call from an Activity that is on screen.")
    }
}

/** Google Play Billing is not usable. [responseCode] is Play's `BillingResponseCode`. */
class BillingUnavailableError(
    val responseCode: Int,
    message: String = "Google Play Billing failed with ${billingCodeName(responseCode)} ($responseCode): ${billingAdvice(responseCode)}",
) : TinkerError(message)

/** Play did not return the product, or the base plan has no offer. */
class ProductUnavailableError(val productId: String) :
    TinkerError(
        "Product '$productId' is not available from Google Play. Check that the product (and for a subscription the base plan) " +
            "is active in Play Console, the app is installed from a Play testing track, " +
            "and the signed-in Google account is a licence tester.",
    )

/** [Tinker.purchase] was asked to replace a subscription the customer does not currently own. */
class NothingToReplaceError(val productId: String) :
    TinkerError("No active Play purchase of '$productId' to replace. Check that the customer owns it with this Google account.")

/** Tinker Pay needs an identified customer. */
class LoginRequiredError : TinkerError("Tinker Pay needs a signed-in customer. Call Tinker.logIn(customerToken) first.")

/** The merchant keeps digital products on store billing in native apps. */
class UseStoreBillingError : TinkerError(
    "This product must be bought with Tinker.purchase inside the app, or the merchant must allow Tinker Pay for digital products " +
        "in Purchase rules in the Tinker dashboard.",
)

/** The wallet method is not available on Android: only Google Pay is. Offer a method from [Tinker.paymentMethods]. */
class WalletNotSupportedError(val method: String) :
    TinkerError("The wallet method '$method' is not available on Android. Offer a method from Tinker.paymentMethods().")

internal fun billingCodeName(code: Int) = when (code) {
    Code.SERVICE_TIMEOUT -> "SERVICE_TIMEOUT"
    Code.FEATURE_NOT_SUPPORTED -> "FEATURE_NOT_SUPPORTED"
    Code.SERVICE_DISCONNECTED -> "SERVICE_DISCONNECTED"
    Code.SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE"
    Code.BILLING_UNAVAILABLE -> "BILLING_UNAVAILABLE"
    Code.ITEM_UNAVAILABLE -> "ITEM_UNAVAILABLE"
    Code.DEVELOPER_ERROR -> "DEVELOPER_ERROR"
    Code.ITEM_ALREADY_OWNED -> "ITEM_ALREADY_OWNED"
    Code.ITEM_NOT_OWNED -> "ITEM_NOT_OWNED"
    Code.NETWORK_ERROR -> "NETWORK_ERROR"
    else -> "ERROR"
}

internal fun billingAdvice(code: Int) = when (code) {
    Code.SERVICE_TIMEOUT, Code.SERVICE_DISCONNECTED, Code.SERVICE_UNAVAILABLE, Code.NETWORK_ERROR ->
        "Google Play could not be reached. Check the network and that the Play Store is installed and up to date, then retry."
    Code.FEATURE_NOT_SUPPORTED -> "The Play Store on this device does not support this feature. Update the Play Store."
    Code.BILLING_UNAVAILABLE ->
        "Billing is unavailable. Use a device or emulator image with the Play Store, signed in to a Google account, " +
            "and check the account's payment settings."
    Code.ITEM_UNAVAILABLE -> "The product cannot be bought. Check it is active in Play Console and available in the customer's country."
    Code.DEVELOPER_ERROR ->
        "The app is set up wrongly. Check the package name and signing key match the app in Play Console " +
            "and the app is installed from a Play testing track."
    Code.ITEM_ALREADY_OWNED -> "The customer already owns this product. Call restorePurchases() to sync it."
    Code.ITEM_NOT_OWNED -> "The customer does not own this product."
    else -> "Unexpected Play error. Retry; if it persists check Play Console and the Play Store app."
}

private val API_HINTS = mapOf(
    "INVALID_STORE_TRANSACTION" to "Tinker only accepts purchases Google Play reports as valid. Buy from a build installed from a Play testing track.",
    "BUNDLE_ID_MISMATCH" to "The app's package name differs from the one saved for Google Play in Tinker.",
    "STORE_PRODUCT_NOT_FOUND" to "Add this Play product ID (subscriptionId:basePlanId for a subscription) to a Tinker product's store product IDs.",
    "STORE_PRODUCT_MISMATCH" to "The purchased product does not match the Tinker product. Check its store product ID and type.",
    "STORE_NOT_CONFIGURED" to "Save the Google Play credentials for this app in the Tinker dashboard.",
    "ACCOUNT_TOKEN_MISMATCH" to "The purchase was made for another Tinker customer. Check logIn and logOut calls.",
    "TRANSACTION_ALREADY_CLAIMED" to "This purchase belongs to another customer. Call restorePurchases().",
    "RECEIPT_ALREADY_IN_USE" to "This purchase belongs to another customer and your restore behavior keeps it there.",
    "STORE_UNAVAILABLE" to "Google could not be reached or refused the saved credentials. Check the credentials; the purchase is sent again.",
    "PAYMENT_METHOD_NOT_AVAILABLE" to "Call paymentMethods(currency, country) and pay with a method it lists.",
    "STORE_BILLED_SUBSCRIPTION" to "This subscription is billed by Google Play. Call showManageSubscriptions().",
    "RATE_LIMIT_EXCEEDED" to "Too many requests. Wait a minute and retry.",
)

private fun describe(status: Int, code: String?, message: String, requestId: String?): String {
    val hint = code?.let(API_HINTS::get) ?: API_HINTS["RATE_LIMIT_EXCEEDED"].takeIf { status == 429 }
    val detail = "(HTTP $status${code?.let { ", $it" }.orEmpty()}${requestId?.let { ", request ID $it" }.orEmpty()})"
    return listOfNotNull(message, hint?.let { "To fix: $it" }, detail).joinToString(" ")
}
