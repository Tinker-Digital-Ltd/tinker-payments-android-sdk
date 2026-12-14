package co.ke.tinker.payments.sample

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import co.ke.tinker.payments.android.CustomerInfo
import co.ke.tinker.payments.android.Package
import co.ke.tinker.payments.android.PaymentDetails
import co.ke.tinker.payments.android.PaymentMethod
import co.ke.tinker.payments.android.PaymentResult
import co.ke.tinker.payments.android.PaywallResult
import co.ke.tinker.payments.android.PurchaseResult
import co.ke.tinker.payments.android.Tinker
import co.ke.tinker.payments.android.TinkerError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private lateinit var list: LinearLayout
    private lateinit var methods: LinearLayout
    private lateinit var status: TextView
    private var firstPackage: Package? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        val key = EditText(this).apply { hint = "Public key (pk_test_...)"; inputType = InputType.TYPE_CLASS_TEXT }
        val url = EditText(this).apply { hint = "Base URL (optional, http://10.0.2.2:8080)"; inputType = InputType.TYPE_TEXT_VARIATION_URI }
        val load = Button(this).apply { text = "Load offerings" }
        val paywall = Button(this).apply { text = "Show paywall" }
        val restore = Button(this).apply { text = "Restore purchases" }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        status = TextView(this)
        val token = EditText(this).apply { hint = "Tinker Pay: customer token"; inputType = InputType.TYPE_CLASS_TEXT }
        val currency = EditText(this).apply { hint = "Currency (USD, KES)"; inputType = InputType.TYPE_CLASS_TEXT }
        val contact = EditText(this).apply { hint = "Phone (mobile money) or email"; inputType = InputType.TYPE_CLASS_TEXT }
        val payWith = Button(this).apply { text = "Pay with Tinker Pay: log in and list methods" }
        methods = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listOf(key, url, load, paywall, restore, list, token, currency, contact, payWith, methods, status).forEach(root::addView)
        setContentView(ScrollView(this).apply { addView(root) })

        load.setOnClickListener {
            Tinker.configure(applicationContext, key.text.toString().trim(), url.text.toString().trim().ifEmpty { null })
            list.removeAllViews()
            ui { Tinker.offerings().current?.packages.orEmpty().forEach(::addBuyButton) }
        }
        payWith.setOnClickListener {
            methods.removeAllViews()
            ui {
                Tinker.logIn(token.text.toString().trim())
                firstPackage = Tinker.offerings().current?.packages?.firstOrNull()
                Tinker.paymentMethods(currency.text.toString().trim().uppercase()).forEach { addMethodButton(it, contact.text.toString().trim()) }
            }
        }
        paywall.setOnClickListener {
            ui {
                when (val result = Tinker.presentPaywall(this@MainActivity)) {
                    is PaywallResult.Purchased -> show(result.customerInfo)
                    is PaywallResult.Restored -> show(result.customerInfo)
                    PaywallResult.Dismissed -> status.text = "Paywall dismissed"
                }
            }
        }
        restore.setOnClickListener { ui { show(Tinker.restorePurchases()) } }
    }

    private fun addBuyButton(pkg: Package) {
        val label = "${pkg.product.name}: " + if (pkg.isAvailable) pkg.formattedPrice else "unavailable in Play"
        list.addView(
            Button(this).apply {
                text = label
                setOnClickListener {
                    ui {
                        when (val result = Tinker.purchase(this@MainActivity, pkg)) {
                            is PurchaseResult.Success -> show(result.customerInfo)
                            PurchaseResult.UserCancelled -> status.text = "Cancelled"
                            PurchaseResult.Pending -> status.text = "Pending: access is granted once the payment completes"
                        }
                    }
                }
            },
        )
    }

    private fun addMethodButton(method: PaymentMethod, contact: String) {
        methods.addView(
            Button(this).apply {
                text = "Pay with ${method.name}"
                setOnClickListener {
                    val pkg = firstPackage ?: return@setOnClickListener
                    val details = if (contact.contains("@")) PaymentDetails(email = contact) else PaymentDetails(phone = contact)
                    ui {
                        when (val result = Tinker.pay(this@MainActivity, pkg, method, details)) {
                            is PaymentResult.Success -> show(result.customerInfo)
                            is PaymentResult.Pending -> status.text = "Still pending: ${result.paymentId}"
                            PaymentResult.Cancelled -> status.text = "Left the payment page"
                            is PaymentResult.Failed -> status.text = "Payment ${result.status}"
                        }
                    }
                }
            },
        )
    }

    private fun show(info: CustomerInfo) {
        status.text = "Active entitlements: " + info.entitlements.active.keys.ifEmpty { setOf("none") }.joinToString()
    }

    private fun ui(block: suspend () -> Unit) = scope.launch {
        try {
            block()
        } catch (e: TinkerError) {
            status.text = e.message
        } catch (e: IllegalArgumentException) {
            status.text = e.message
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
