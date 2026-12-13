package co.ke.tinker.payments.android

import android.app.Activity
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

internal class TinkerPay(
    private val api: ApiClient,
    private val identity: Identity,
    private val page: PaymentPage,
    private val customerInfo: suspend () -> CustomerInfo,
) {
    private fun requireLogin() {
        if (identity.token == null) throw LoginRequiredError()
    }

    suspend fun paymentMethods(currency: String, country: String?): List<PaymentMethod> {
        requireLogin()
        val query = "?currency=" + currency + (country?.let { "&country=$it" } ?: "")
        val methods = api.call("GET", "client/payment_methods$query").getJSONArray("methods")
        return List(methods.length()) { parsePaymentMethod(methods.getJSONObject(it)) }.filter { it.completes != "wallet" }
    }

    suspend fun pay(
        activity: Activity,
        target: JSONObject,
        method: PaymentMethod,
        details: PaymentDetails,
    ): PaymentResult {
        requireLogin()
        if (method.completes == "wallet") throw WalletNotSupportedError(method.method)
        val body = target.put("method", method.method)
        mapOf("phone" to details.phone, "email" to details.email, "name" to details.name, "country" to details.country)
            .forEach { (key, value) -> value?.let { body.put(key, it) } }
        val before = customerInfo().grants()
        val payment = parseClientPayment(start(body, UUID.randomUUID().toString()))
        return settle(activity, payment, before)
    }

    suspend fun cancelSubscription(id: String): CustomerInfo {
        requireLogin()
        api.call("POST", "client/subscriptions/" + java.net.URLEncoder.encode(id, "UTF-8") + "/cancel", JSONObject())
        return customerInfo()
    }

    private suspend fun start(body: JSONObject, key: String): JSONObject {
        for (attempt in 1..MAX_START_ATTEMPTS) {
            try {
                val reply = api.execute("POST", "client/payments", body, extraHeaders = mapOf("Idempotency-Key" to key))
                if (reply.status != 202) return reply.data
            } catch (e: NetworkError) {
                if (attempt == MAX_START_ATTEMPTS) throw e
            } catch (e: ApiError) {
                if (e.code == "USE_STORE_BILLING") throw UseStoreBillingError()
                if (e.code != "INITIATION_UNAVAILABLE" || attempt == MAX_START_ATTEMPTS) throw e
            }
            delay(RETRY_MS)
        }
        throw ApiError(202, "PAYMENT_STILL_STARTING", "Tinker is still starting the payment. Check the customer's info before paying again.")
    }

    private suspend fun settle(activity: Activity, payment: ClientPayment, before: List<Any>): PaymentResult {
        val isSubscription = payment.type == "subscription"
        val status: suspend () -> String = {
            try {
                if (isSubscription) {
                    if (customerInfo().grants() != before) "success" else "pending"
                } else {
                    api.call("GET", "client/payments/${payment.id}").getString("status")
                }
            } catch (e: NetworkError) {
                "pending"
            }
        }
        val outcome = when {
            payment.nextActionType == "redirect" && payment.nextActionUrl != null ->
                page.open(activity, payment.nextActionUrl).let { session ->
                    try {
                        watch(status, REDIRECT_WAIT_MS, session)
                    } finally {
                        session.finish()
                    }
                }
            payment.nextActionType == "await_customer" -> watch(status, AWAIT_WAIT_MS, null)
            isSubscription -> watch(status, SUBSCRIPTION_WAIT_MS, null)
            else -> status().takeIf { it in FINAL }
        }
        return when {
            outcome == null -> PaymentResult.Pending(payment.id)
            outcome == CUSTOMER_LEFT -> PaymentResult.Cancelled
            outcome in PAID -> PaymentResult.Success(grantedInfo(before))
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

    private suspend fun grantedInfo(before: List<Any>): CustomerInfo {
        repeat(REFRESH_ATTEMPTS) {
            val info = customerInfo()
            if (info.grants() != before) return info
            delay(RETRY_MS)
        }
        return customerInfo()
    }

    private companion object {
        const val POLL_MS = 2_500L
        const val RETRY_MS = 1_000L
        const val REDIRECT_WAIT_MS = 15 * 60_000L
        const val AWAIT_WAIT_MS = 2 * 60_000L
        const val SUBSCRIPTION_WAIT_MS = 30_000L
        const val MAX_START_ATTEMPTS = 5
        const val REFRESH_ATTEMPTS = 4
        const val CUSTOMER_LEFT = "customer_left"
        val PAID = setOf("success", "captured", "authorised")
        val FINAL = PAID + setOf("failed", "expired", "cancelled", "blocked", "refunded", "partially_refunded", "reversed")
    }
}

internal fun packageTarget(pkg: Package) = JSONObject().put("offering", pkg.offeringIdentifier).put("package", pkg.identifier)

internal fun productTarget(productId: String) = JSONObject().put("product_id", productId)
