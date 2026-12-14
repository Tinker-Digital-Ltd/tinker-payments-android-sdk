package co.ke.tinker.payments.android

import android.app.Activity
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class Sheets {
    private val busy = AtomicBoolean()

    suspend fun <T> exclusively(activity: Activity, block: suspend () -> T): T {
        activity.requireShowing()
        if (!busy.compareAndSet(false, true)) throw presentationInProgress()
        try {
            return block()
        } finally {
            busy.set(false)
        }
    }
}

internal class TinkerPay(
    private val api: ApiClient,
    private val identity: Identity,
    private val page: PaymentPage,
    private val wallet: WalletGateway,
    private val transport: HttpTransport,
    private val testMode: Boolean,
    private val customerInfo: suspend () -> CustomerInfo,
    private val loadCustomer: suspend (String, String, JSONObject?) -> CustomerInfo,
    private val sheets: Sheets,
) {
    private val attempts = ConcurrentHashMap<String, String>()

    fun forgetAttempts() = attempts.clear()

    private fun requireLogin() {
        if (identity.token == null) throw LoginRequiredError()
    }

    suspend fun paymentMethods(currency: String?, country: String?): List<PaymentMethod> {
        requireLogin()
        val query = listOfNotNull(currency?.let { "currency=${encode(it)}" }, country?.let { "country=${encode(it)}" }).joinToString("&")
        val methods = api.call("GET", "client/payment_methods" + if (query.isEmpty()) "" else "?$query").getJSONArray("methods")
        val all = List(methods.length()) { parsePaymentMethod(methods.getJSONObject(it)) }
        val googlePay = all.any { it.method == GOOGLE_PAY } && try {
            wallet.isReady(testMode, readyToPayRequest())
        } catch (e: Exception) {
            false
        }
        return all.filter { it.completes != "wallet" || (it.method == GOOGLE_PAY && googlePay) }
    }

    suspend fun pay(
        activity: Activity,
        target: JSONObject,
        method: PaymentMethod,
        details: PaymentDetails,
    ): PaymentResult {
        requireLogin()
        if (method.completes == "wallet" && method.method != GOOGLE_PAY) throw WalletNotSupportedError(method.method)
        if (method.completes != "await_customer") activity.requireShowing()
        val body = target.put("method", method.method)
        mapOf("phone" to details.phone, "email" to details.email, "name" to details.name, "country" to details.country)
            .forEach { (key, value) -> value?.let { body.put(key, it) } }
        val fingerprint = body.toString()
        val key = attempts.getOrPut(fingerprint) { UUID.randomUUID().toString() }
        try {
            val payment = parseClientPayment(start(body, key, fingerprint))
            return if (method.completes == "wallet") payWithWallet(activity, payment) else settle(activity, payment)
        } catch (e: NetworkError) {
            attempts[fingerprint] = key
            throw e
        }
    }

    private suspend fun payWithWallet(activity: Activity, payment: ClientPayment): PaymentResult {
        val action = payment.nextAction
        val clientSecret = action?.text("client_secret")
        val key = action?.text("publishable_key")
        if (clientSecret == null || key == null || payment.amount == null || payment.currency == null) {
            throw ApiError(200, "WALLET_ACTION_MISSING", "Tinker did not return the data Google Pay needs. Check that Google Pay is enabled on the Stripe account.")
        }
        suspend fun inspect(): PaymentResult? {
            val intent = try {
                stripe(key, "payment_intents/${encode(clientSecret.substringBefore("_secret_"))}?client_secret=${encode(clientSecret)}", null).second
            } catch (e: NetworkError) {
                return null
            }
            val status = intent.text("status")
            val redirect = intent.optJSONObject("next_action")?.optJSONObject("redirect_to_url")?.text("url")
            return when {
                status in CONFIRMED -> settle(activity, payment.copy(nextAction = JSONObject().put("type", "await_customer")))
                status == "requires_action" && redirect != null -> settle(activity, payment.copy(nextAction = JSONObject().put("type", "redirect").put("url", redirect)))
                else -> null
            }
        }
        inspect()?.let { return it }
        val request = paymentDataRequest(
            key,
            payment.amount,
            payment.currency,
            action.text("country") ?: Locale.getDefault().country.ifEmpty { "US" },
            action.text("merchant_name") ?: wallet.appName,
        )
        val token = try {
            stripeTokenId(sheets.exclusively(activity) { wallet.load(activity, key.startsWith("pk_test_"), request) } ?: return PaymentResult.Cancelled)
        } catch (e: WalletFailure) {
            return PaymentResult.Failed("wallet_error")
        } catch (e: JSONException) {
            return PaymentResult.Failed("wallet_error")
        }
        val created = stripe(key, "payment_methods", mapOf("type" to "card", "card[token]" to token))
        val method = created.second.text("id")
        if (created.first !in 200..299 || method == null) return PaymentResult.Failed(created.second.errorCode())
        val confirmed = try {
            stripe(
                key,
                "payment_intents/${encode(clientSecret.substringBefore("_secret_"))}/confirm",
                listOfNotNull("client_secret" to clientSecret, "payment_method" to method, action.text("return_url")?.let { "return_url" to it }).toMap(),
            )
        } catch (e: NetworkError) {
            return inspect() ?: throw e
        }
        val intent = confirmed.second
        val status = intent.text("status") ?: "failed"
        val redirect = intent.optJSONObject("next_action")?.optJSONObject("redirect_to_url")?.text("url")
        return when {
            confirmed.first !in 200..299 -> inspect() ?: PaymentResult.Failed(intent.errorCode())
            status == "requires_action" && redirect != null -> settle(activity, payment.copy(nextAction = JSONObject().put("type", "redirect").put("url", redirect)))
            status in CONFIRMED -> settle(activity, payment.copy(nextAction = JSONObject().put("type", "await_customer")))
            else -> PaymentResult.Failed(status)
        }
    }

    private suspend fun stripe(key: String, path: String, fields: Map<String, String>?): Pair<Int, JSONObject> {
        val reply = try {
            transport.execute(
                HttpRequest(
                    if (fields == null) "GET" else "POST",
                    "https://api.stripe.com/v1/$path",
                    mapOf("Authorization" to "Bearer $key", "Content-Type" to "application/x-www-form-urlencoded"),
                    fields?.entries?.joinToString("&") { "${it.key}=${encode(it.value)}" },
                ),
            )
        } catch (e: IOException) {
            throw NetworkError(e)
        }
        val json = try {
            JSONObject(reply.body)
        } catch (e: JSONException) {
            JSONObject()
        }
        return reply.status to json
    }

    private fun JSONObject.errorCode() = optJSONObject("error")?.text("code") ?: "failed"

    private fun JSONObject.text(key: String) = if (isNull(key)) null else optString(key).ifEmpty { null }

    suspend fun cancelSubscription(id: String): CustomerInfo {
        requireLogin()
        return loadCustomer("POST", "client/subscriptions/${encode(id)}/cancel", JSONObject())
    }

    private suspend fun start(body: JSONObject, key: String, fingerprint: String): JSONObject {
        for (attempt in 1..MAX_START_ATTEMPTS) {
            var retryAfter: Long? = null
            try {
                val reply = api.execute("POST", "client/payments", body, extraHeaders = mapOf("Idempotency-Key" to key))
                if (reply.status != 202) {
                    attempts.remove(fingerprint)
                    return reply.data
                }
                retryAfter = reply.retryAfter
            } catch (e: NetworkError) {
                if (attempt == MAX_START_ATTEMPTS) throw e
            } catch (e: ApiError) {
                val retryable = e.httpStatus == 408 || e.httpStatus == 429 || e.httpStatus >= 500
                if (!retryable) attempts.remove(fingerprint)
                if (e.code == "USE_STORE_BILLING") throw UseStoreBillingError()
                if (!retryable || attempt == MAX_START_ATTEMPTS) throw e
                retryAfter = e.retryAfter
            }
            if (attempt < MAX_START_ATTEMPTS) delay(backoff(retryAfter))
        }
        throw ApiError(202, "PAYMENT_STILL_STARTING", "Tinker is still starting the payment. Check the customer's info before paying again.")
    }

    private suspend fun settle(activity: Activity, payment: ClientPayment): PaymentResult {
        val route = if (payment.type == "subscription") "client/subscriptions/${encode(payment.id)}" else "client/payments/${payment.id}"
        val status: suspend () -> String = {
            try {
                api.call("GET", route).getString("status")
            } catch (e: NetworkError) {
                "pending"
            } catch (e: ApiError) {
                if (e.httpStatus != 429 && e.httpStatus < 500) throw e
                e.retryAfter?.let { delay(it.coerceAtMost(MAX_RETRY_AFTER_S) * 1000) }
                "pending"
            }
        }
        val action = payment.nextAction
        val actionType = action?.text("type")
        val actionUrl = action?.text("url")
        val outcome = when {
            actionType == "redirect" && actionUrl != null ->
                sheets.exclusively(activity) {
                    page.open(activity, actionUrl).let { session ->
                        try {
                            watch(status, REDIRECT_WAIT_MS, session)
                        } finally {
                            session.finish()
                        }
                    }
                }
            actionType == "await_customer" -> watch(status, AWAIT_WAIT_MS, null)
            else -> status().takeIf { it in FINAL }
        }
        return when {
            outcome == null -> PaymentResult.Pending(payment.id)
            outcome == CUSTOMER_LEFT -> PaymentResult.Cancelled
            outcome in PAID -> PaymentResult.Success(grantedInfo(payment.entitlementIds))
            else -> PaymentResult.Failed(outcome)
        }
    }

    private suspend fun watch(status: suspend () -> String, totalMs: Long, session: PageSession?): String? =
        withTimeoutOrNull(totalMs) {
            var outcome: String? = null
            while (outcome == null) {
                val current = status()
                outcome = when {
                    current in FINAL -> current
                    session == null -> {
                        delay(POLL_MS)
                        null
                    }
                    withTimeoutOrNull(POLL_MS) { session.returned.await() } != null -> status().takeIf { it in FINAL } ?: CUSTOMER_LEFT
                    else -> null
                }
            }
            outcome
        }

    private suspend fun grantedInfo(entitlementIds: List<String>): CustomerInfo {
        repeat(REFRESH_ATTEMPTS) {
            val info = customerInfo()
            if (entitlementIds.all { it in info.entitlements.active }) return info
            delay(RETRY_MS)
        }
        return customerInfo()
    }

    private fun backoff(retryAfter: Long?) = maxOf(RETRY_MS, (retryAfter ?: 0).coerceAtMost(MAX_RETRY_AFTER_S) * 1000)

    private companion object {
        const val POLL_MS = 2_500L
        const val RETRY_MS = 1_000L
        const val MAX_RETRY_AFTER_S = 30L
        const val REDIRECT_WAIT_MS = 10 * 60_000L
        const val AWAIT_WAIT_MS = 2 * 60_000L
        const val MAX_START_ATTEMPTS = 5
        const val REFRESH_ATTEMPTS = 4
        const val GOOGLE_PAY = "google_pay"
        val CONFIRMED = setOf("succeeded", "processing", "requires_capture")
        const val CUSTOMER_LEFT = "customer_left"
        val PAID = setOf("success", "captured", "partially_refunded")
        val FINAL = PAID + setOf("failed", "expired", "cancelled", "blocked", "refunded", "reversed")
    }
}

internal fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun packageTarget(pkg: Package) = JSONObject().put("offering", pkg.offeringIdentifier).put("package", pkg.identifier)

internal fun productTarget(productId: String) = JSONObject().put("product_id", productId)
