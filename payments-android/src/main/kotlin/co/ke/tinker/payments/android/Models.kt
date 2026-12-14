package co.ke.tinker.payments.android

import com.android.billingclient.api.ProductDetails
import org.json.JSONArray
import org.json.JSONObject

/** One entitlement of a customer. Dates are ISO-8601 strings as sent by Tinker. */
data class EntitlementStatus(
    val identifier: String,
    val isActive: Boolean,
    val willRenew: Boolean,
    val periodType: String,
    val store: String?,
    val productIdentifier: String?,
    val latestPurchaseDate: String?,
    val originalPurchaseDate: String?,
    val expirationDate: String?,
    val gracePeriodExpirationDate: String?,
    val unsubscribeDetectedAt: String?,
    val billingIssueDetectedAt: String?,
    val isSandbox: Boolean,
) {
    /** The backend's JSON shape as plain maps and lists, for bridges. */
    fun toJson(): Map<String, Any?> = mapOf(
        "identifier" to identifier,
        "is_active" to isActive,
        "will_renew" to willRenew,
        "period_type" to periodType,
        "store" to store,
        "product_identifier" to productIdentifier,
        "latest_purchase_date" to latestPurchaseDate,
        "original_purchase_date" to originalPurchaseDate,
        "expiration_date" to expirationDate,
        "grace_period_expiration_date" to gracePeriodExpirationDate,
        "unsubscribe_detected_at" to unsubscribeDetectedAt,
        "billing_issue_detected_at" to billingIssueDetectedAt,
        "is_sandbox" to isSandbox,
    )
}

data class Entitlements(val active: Map<String, EntitlementStatus>, val all: Map<String, EntitlementStatus>)

data class NonSubscriptionTransaction(
    val id: String,
    val productIdentifier: String,
    val purchaseDate: String,
    val store: String?,
    val isSandbox: Boolean,
) {
    internal fun toJson(): Map<String, Any?> = mapOf(
        "id" to id,
        "product_identifier" to productIdentifier,
        "purchase_date" to purchaseDate,
        "store" to store,
        "is_sandbox" to isSandbox,
    )
}

data class CustomerInfo(
    val externalCustomerId: String,
    val aliases: List<String>,
    val firstSeen: String,
    val managementUrl: String?,
    val entitlements: Entitlements,
    val activeSubscriptions: List<String>,
    val allPurchasedProductIdentifiers: List<String>,
    val latestExpirationDate: String?,
    val nonSubscriptionTransactions: List<NonSubscriptionTransaction>,
    val attributes: Map<String, Any?>,
    /** Passed to Play as `obfuscatedAccountId` on every purchase. */
    val appAccountToken: String,
) {
    /** The backend's JSON shape as plain maps and lists, for bridges. */
    fun toJson(): Map<String, Any?> = mapOf(
        "external_customer_id" to externalCustomerId,
        "aliases" to aliases,
        "first_seen" to firstSeen,
        "management_url" to managementUrl,
        "entitlements" to mapOf(
            "active" to entitlements.active.mapValues { it.value.toJson() },
            "all" to entitlements.all.mapValues { it.value.toJson() },
        ),
        "active_subscriptions" to activeSubscriptions,
        "all_purchased_product_identifiers" to allPurchasedProductIdentifiers,
        "latest_expiration_date" to latestExpirationDate,
        "non_subscription_transactions" to nonSubscriptionTransactions.map { it.toJson() },
        "attributes" to attributes,
        "app_account_token" to appAccountToken,
    )
}

data class Product(
    val id: String,
    val type: String,
    val name: String,
    val price: Double,
    val currency: String,
    val accessPeriod: String?,
    val productType: String?,
    val storeProductIds: Map<String, String>,
    /** Digital goods are bought with Play billing in the app unless the merchant allows Tinker Pay for them. */
    val digital: Boolean,
    val isActive: Boolean,
    val createdAt: String,
) {
    fun toJson(): Map<String, Any?> = buildMap {
        put("id", id)
        put("type", type)
        put("name", name)
        put("price", price)
        put("currency", currency)
        put("access_period", accessPeriod)
        productType?.let { put("product_type", it) }
        put("store_product_ids", storeProductIds)
        put("digital", digital)
        put("is_active", isActive)
        put("created_at", createdAt)
    }

    val isSubscription get() = type == "subscription"
    internal val playProductId get() = storeProductIds["PLAY_STORE"]
}

/**
 * A product of an [Offering] with what Google Play returned for it.
 * [productDetails] and [formattedPrice] are null and [isAvailable] is false when Play did not return the product.
 * With a `pk_test_` key such a package is available through Tinker's test store: [productDetails] stays null and
 * [formattedPrice] is the Tinker product's price.
 */
class Package internal constructor(
    val identifier: String,
    val billingPeriod: String?,
    val product: Product,
    val offeringIdentifier: String,
    val productDetails: ProductDetails?,
    val formattedPrice: String?,
    val isAvailable: Boolean,
    internal val storeProduct: StoreProduct? = null,
    internal val offerToken: String? = null,
) {
    internal val isTestStore get() = isAvailable && storeProduct == null

    /** The backend's package shape plus `offering_identifier`, `store_price` (Play's formatted price) and `is_available`. */
    fun toJson(): Map<String, Any?> = mapOf(
        "identifier" to identifier,
        "billing_period" to billingPeriod,
        "product" to product.toJson(),
        "offering_identifier" to offeringIdentifier,
        "store_price" to formattedPrice,
        "is_available" to isAvailable,
    )
}

data class Offering(
    val identifier: String,
    val displayName: String,
    val metadata: Map<String, Any?>?,
    val packages: List<Package>,
) {
    fun toJson(): Map<String, Any?> = mapOf(
        "identifier" to identifier,
        "display_name" to displayName,
        "metadata" to metadata,
        "packages" to packages.map { it.toJson() },
    )
}

data class Experiment(val id: String, val variant: String)

data class CustomerOfferings(
    val currentOfferingIdentifier: String?,
    val offerings: List<Offering>,
    val experiment: Experiment?,
) {
    val current: Offering? get() = offerings.firstOrNull { it.identifier == currentOfferingIdentifier }

    fun toJson(): Map<String, Any?> = mapOf(
        "current_offering_identifier" to currentOfferingIdentifier,
        "experiment" to experiment?.let { mapOf("id" to it.id, "variant" to it.variant) },
        "offerings" to offerings.map { it.toJson() },
    )
}

internal class RawOfferings(val currentId: String?, val experiment: Experiment?, val offerings: List<RawOffering>)
internal class RawOffering(val identifier: String, val displayName: String, val metadata: Map<String, Any?>?, val packages: List<RawPackage>)
internal class RawPackage(val identifier: String, val billingPeriod: String?, val product: Product, val price: Double?, val currency: String?)

private fun JSONObject.str(key: String): String? = if (isNull(key)) null else getString(key)

internal fun plain(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> value.keys().asSequence().associateWith { plain(value.opt(it)) }
    is JSONArray -> List(value.length()) { plain(value.opt(it)) }
    else -> value
}

@Suppress("UNCHECKED_CAST")
private fun JSONObject.map() = plain(this) as Map<String, Any?>

private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

private fun <T> JSONArray.objects(block: (JSONObject) -> T): List<T> = List(length()) { block(getJSONObject(it)) }

internal fun parseEntitlement(o: JSONObject) = EntitlementStatus(
    identifier = o.getString("identifier"),
    isActive = o.getBoolean("is_active"),
    willRenew = o.getBoolean("will_renew"),
    periodType = o.getString("period_type"),
    store = o.str("store"),
    productIdentifier = o.str("product_identifier"),
    latestPurchaseDate = o.str("latest_purchase_date"),
    originalPurchaseDate = o.str("original_purchase_date"),
    expirationDate = o.str("expiration_date"),
    gracePeriodExpirationDate = o.str("grace_period_expiration_date"),
    unsubscribeDetectedAt = o.str("unsubscribe_detected_at"),
    billingIssueDetectedAt = o.str("billing_issue_detected_at"),
    isSandbox = o.getBoolean("is_sandbox"),
)

private fun entitlementMap(o: JSONObject) = o.keys().asSequence().associateWith { parseEntitlement(o.getJSONObject(it)) }

internal fun parseCustomerInfo(o: JSONObject): CustomerInfo {
    val ent = o.getJSONObject("entitlements")
    return CustomerInfo(
        externalCustomerId = o.getString("external_customer_id"),
        aliases = o.getJSONArray("aliases").strings(),
        firstSeen = o.getString("first_seen"),
        managementUrl = o.str("management_url"),
        entitlements = Entitlements(entitlementMap(ent.getJSONObject("active")), entitlementMap(ent.getJSONObject("all"))),
        activeSubscriptions = o.getJSONArray("active_subscriptions").strings(),
        allPurchasedProductIdentifiers = o.getJSONArray("all_purchased_product_identifiers").strings(),
        latestExpirationDate = o.str("latest_expiration_date"),
        nonSubscriptionTransactions = o.getJSONArray("non_subscription_transactions").objects {
            NonSubscriptionTransaction(
                it.getString("id"),
                it.getString("product_identifier"),
                it.getString("purchase_date"),
                it.str("store"),
                it.optBoolean("is_sandbox"),
            )
        },
        attributes = o.getJSONObject("attributes").map(),
        appAccountToken = o.getString("app_account_token"),
    )
}

internal fun parseProduct(o: JSONObject): Product {
    val ids = o.getJSONObject("store_product_ids")
    return Product(
        id = o.getString("id"),
        type = o.getString("type"),
        name = o.getString("name"),
        price = o.getDouble("price"),
        currency = o.getString("currency"),
        accessPeriod = o.str("access_period"),
        productType = o.str("product_type"),
        storeProductIds = ids.keys().asSequence().associateWith { ids.getString(it) },
        digital = o.optBoolean("digital", true),
        isActive = o.getBoolean("is_active"),
        createdAt = o.getString("created_at"),
    )
}

internal fun parseOfferings(o: JSONObject) = RawOfferings(
    currentId = o.str("current_offering_identifier"),
    experiment = o.optJSONObject("experiment")?.let { Experiment(it.getString("id"), it.getString("variant")) },
    offerings = o.getJSONArray("offerings").objects { off ->
        RawOffering(
            off.getString("identifier"),
            off.getString("display_name"),
            off.optJSONObject("metadata")?.map(),
            off.getJSONArray("packages").objects {
                RawPackage(
                    it.getString("identifier"),
                    it.str("billing_period"),
                    parseProduct(it.getJSONObject("product")),
                    if (it.isNull("price")) null else it.optDouble("price"),
                    it.str("currency"),
                )
            },
        )
    },
)

/** One input a payment method needs from the customer, sent in [PaymentDetails]. [name] is email, phone, name or country. */
data class PaymentField(val name: String, val required: Boolean)

/** A way to pay through Tinker Pay. [method] is the code sent to Tinker, for example `checkout` or `mobile_money`. */
data class PaymentMethod(val method: String, val name: String, val fields: List<PaymentField>, val completes: String) {
    fun toJson(): Map<String, Any?> = mapOf(
        "method" to method,
        "name" to name,
        "fields" to fields.map { mapOf("name" to it.name, "required" to it.required) },
        "completes" to completes,
    )
}

/** What the customer entered for the method's [PaymentMethod.fields]. */
data class PaymentDetails(
    val phone: String? = null,
    val email: String? = null,
    val name: String? = null,
    val country: String? = null,
)

/** The outcome of [Tinker.pay]. Errors are thrown as [TinkerError]. */
sealed interface PaymentResult {
    data class Success(val customerInfo: CustomerInfo) : PaymentResult

    /**
     * Still waiting when the SDK stopped watching. [paymentId] is the payment ID, or the subscription ID when a
     * subscription was bought. Watch `customerInfoUpdates` or call `customerInfo()` later.
     */
    data class Pending(val paymentId: String) : PaymentResult

    /** The customer left the payment page before it finished. */
    data object Cancelled : PaymentResult

    /** The payment ended without collecting money; [status] is Tinker's final status, for example `failed` or `expired`. */
    data class Failed(val status: String) : PaymentResult
}

internal data class ClientPayment(
    val id: String,
    val type: String,
    val nextActionType: String,
    val nextActionUrl: String?,
    val entitlementIds: List<String>,
    val amount: String?,
    val currency: String?,
    val nextAction: JSONObject?,
)

internal fun parsePaymentMethod(o: JSONObject) = PaymentMethod(
    o.getString("method"),
    o.getString("name"),
    o.getJSONArray("fields").objects { PaymentField(it.getString("name"), it.getBoolean("required")) },
    o.getString("completes"),
)

internal fun parseClientPayment(o: JSONObject) = ClientPayment(
    o.getString("id"),
    o.getString("type"),
    o.optJSONObject("next_action")?.getString("type") ?: "none",
    o.optJSONObject("next_action")?.optString("url")?.takeIf { it.isNotEmpty() },
    o.optJSONArray("entitlement_ids")?.strings().orEmpty(),
    if (o.isNull("amount")) null else o.get("amount").toString(),
    if (o.isNull("currency")) null else o.getString("currency"),
    o.optJSONObject("next_action"),
)
