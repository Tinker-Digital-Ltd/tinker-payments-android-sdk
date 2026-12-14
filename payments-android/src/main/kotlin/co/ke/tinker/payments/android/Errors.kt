package co.ke.tinker.payments.android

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

/** Tinker answered with an error. [code] is the backend error code, for example `STORE_PRODUCT_NOT_FOUND`. */
class ApiError(
    val httpStatus: Int,
    val code: String?,
    message: String,
    val requestId: String? = null,
) : TinkerError(message)

/** Google Play Billing is not usable. [responseCode] is Play's `BillingResponseCode`. */
class BillingUnavailableError(val responseCode: Int) :
    TinkerError("Google Play Billing failed with ${billingCodeName(responseCode)} ($responseCode): ${billingAdvice(responseCode)}")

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
