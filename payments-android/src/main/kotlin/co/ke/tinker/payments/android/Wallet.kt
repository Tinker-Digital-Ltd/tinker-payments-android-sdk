package co.ke.tinker.payments.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.wallet.AutoResolveHelper
import com.google.android.gms.wallet.IsReadyToPayRequest
import com.google.android.gms.wallet.PaymentData
import com.google.android.gms.wallet.PaymentDataRequest
import com.google.android.gms.wallet.Wallet
import com.google.android.gms.wallet.WalletConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency
import kotlin.coroutines.resume

internal class WalletFailure(val code: Int) : Exception("Google Pay failed with status $code")

internal interface WalletGateway {
    val appName: String

    suspend fun isReady(test: Boolean, request: String): Boolean

    suspend fun load(activity: Activity, test: Boolean, request: String): String?
}

private fun cardMethod(tokenization: JSONObject?) = JSONObject()
    .put("type", "CARD")
    .put(
        "parameters",
        JSONObject()
            .put("allowedAuthMethods", JSONArray(listOf("PAN_ONLY", "CRYPTOGRAM_3DS")))
            .put("allowedCardNetworks", JSONArray(listOf("AMEX", "DISCOVER", "JCB", "MASTERCARD", "VISA"))),
    )
    .also { if (tokenization != null) it.put("tokenizationSpecification", tokenization) }

private fun walletRequest(card: JSONObject) = JSONObject()
    .put("apiVersion", 2)
    .put("apiVersionMinor", 0)
    .put("allowedPaymentMethods", JSONArray().put(card))

internal fun readyToPayRequest(): String = walletRequest(cardMethod(null)).toString()

internal fun paymentDataRequest(publishableKey: String, amount: String, currency: String, country: String, merchantName: String): String {
    val stripe = JSONObject()
        .put("type", "PAYMENT_GATEWAY")
        .put(
            "parameters",
            JSONObject()
                .put("gateway", "stripe")
                .put("stripe:version", "2018-10-31")
                .put("stripe:publishableKey", publishableKey),
        )
    return walletRequest(cardMethod(stripe))
        .put("merchantInfo", JSONObject().put("merchantName", merchantName))
        .put(
            "transactionInfo",
            JSONObject()
                .put("totalPriceStatus", "FINAL")
                .put("totalPrice", BigDecimal(amount).setScale(minorUnits(currency), RoundingMode.HALF_UP).toPlainString())
                .put("currencyCode", currency)
                .put("countryCode", country),
        )
        .toString()
}

internal fun minorUnits(currency: String): Int =
    runCatching { Currency.getInstance(currency.uppercase()).defaultFractionDigits }.getOrDefault(2).takeIf { it >= 0 } ?: 2

internal fun stripeTokenId(paymentData: String): String =
    JSONObject(JSONObject(paymentData).getJSONObject("paymentMethodData").getJSONObject("tokenizationData").getString("token")).getString("id")

private fun walletClient(context: Context, test: Boolean) = Wallet.getPaymentsClient(
    context,
    Wallet.WalletOptions.Builder()
        .setEnvironment(if (test) WalletConstants.ENVIRONMENT_TEST else WalletConstants.ENVIRONMENT_PRODUCTION)
        .build(),
)

internal class GooglePayWallet(private val context: Context) : WalletGateway {
    override val appName: String get() = context.applicationInfo.loadLabel(context.packageManager).toString()

    override suspend fun isReady(test: Boolean, request: String): Boolean = suspendCancellableCoroutine { cont ->
        walletClient(context, test).isReadyToPay(IsReadyToPayRequest.fromJson(request))
            .addOnCompleteListener { cont.resume(it.isSuccessful && it.result == true) }
    }

    override suspend fun load(activity: Activity, test: Boolean, request: String): String? = WalletActivity.relay.run {
        activity.startActivity(
            Intent(activity, WalletActivity::class.java).putExtra(WalletActivity.TEST, test).putExtra(WalletActivity.REQUEST, request),
        )
    }
}

internal class SheetRelay {
    private val lock = Mutex()

    @Volatile
    private var pending: CompletableDeferred<String?>? = null

    fun current() = pending

    suspend fun run(start: () -> Unit): String? = lock.withLock {
        val result = CompletableDeferred<String?>()
        pending = result
        try {
            start()
            result.await()
        } finally {
            pending = null
        }
    }
}

internal class WalletActivity : Activity() {
    private var mine: CompletableDeferred<String?>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mine = relay.current()
        if (savedInstanceState != null) {
            mine?.complete(null)
            finish()
            return
        }
        val request = PaymentDataRequest.fromJson(intent.getStringExtra(REQUEST)!!)
        walletClient(this, intent.getBooleanExtra(TEST, false)).loadPaymentData(request).addOnCompleteListener {
            val error = it.exception
            when {
                it.isSuccessful -> finishWith { complete(it.result.toJson()) }
                error is ResolvableApiException -> error.startResolutionForResult(this, SHEET)
                else -> finishWith { completeExceptionally(WalletFailure((error as? ApiException)?.statusCode ?: CommonStatusCodes.ERROR)) }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        finishWith {
            when (resultCode) {
                RESULT_OK -> complete(data?.let { PaymentData.getFromIntent(it)?.toJson() })
                RESULT_CANCELED -> complete(null)
                else -> completeExceptionally(WalletFailure(data?.let { AutoResolveHelper.getStatusFromIntent(it)?.statusCode } ?: resultCode))
            }
        }
    }

    override fun onDestroy() {
        mine?.complete(null)
        super.onDestroy()
    }

    private fun finishWith(settle: CompletableDeferred<String?>.() -> Unit) {
        mine?.settle()
        finish()
    }

    companion object {
        const val TEST = "test"
        const val REQUEST = "request"
        private const val SHEET = 7101

        val relay = SheetRelay()
    }
}
