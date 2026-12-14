package co.ke.tinker.payments.android

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

internal class ActivityPaywall : PaywallScreen {
    override fun show(activity: Activity, model: PaywallModel) {
        PaywallActivity.model = model
        model.result.invokeOnCompletion { if (PaywallActivity.model === model) PaywallActivity.model = null }
        activity.startActivity(Intent(activity, PaywallActivity::class.java))
    }
}

internal class PaywallActivity : Activity() {
    private var bound: PaywallModel? = null
    private val buyButtons = mutableMapOf<String, Button>()
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var restore: Button
    private lateinit var close: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        setTheme(if (night) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        val model = model
        if (model == null || model.state is PaywallState.Closed) {
            finish()
            return
        }
        bound = model
        setContentView(build(model))
        model.activity = this
        model.onChange = { runOnUiThread { render(model) } }
        render(model)
    }

    private fun build(model: PaywallModel): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        val header = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        header.addView(text(model.name, android.R.style.TextAppearance_Material_Title), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        close = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Close"
            contentDescription = "Close"
            setOnClickListener { model.dismiss() }
        }
        header.addView(close)
        column.addView(header)
        model.title?.let { column.addView(text(it, android.R.style.TextAppearance_Material_Headline).also { v -> v.setPadding(0, dp(16), 0, 0) }) }
        model.subtitle?.let { column.addView(text(it, android.R.style.TextAppearance_Material_Body1).also { v -> v.setPadding(0, dp(8), 0, 0) }) }
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            dividerDrawable = obtainStyledAttributes(intArrayOf(android.R.attr.listDivider)).let { a -> a.getDrawable(0).also { a.recycle() } }
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            setPadding(0, dp(16), 0, 0)
        }
        model.rows.forEach { row ->
            val offer = "${row.price} ${row.period}".trim()
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(16), 0, dp(16))
            }
            box.addView(text(row.name, android.R.style.TextAppearance_Material_Subhead))
            box.addView(text(offer, android.R.style.TextAppearance_Material_Body1))
            buyButtons[row.id] = Button(this).apply {
                text = "Buy"
                contentDescription = "Buy ${row.name}, $offer"
                setOnClickListener { model.buy(row.id) }
            }.also { box.addView(it) }
            rows.addView(box)
        }
        column.addView(rows)
        progress = ProgressBar(this).apply { contentDescription = "Working" }
        column.addView(progress)
        message = text("", android.R.style.TextAppearance_Material_Body1).apply {
            setTextColor(resources.getColor(android.R.color.holo_red_light, theme))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(message)
        restore = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Restore purchases"
            contentDescription = "Restore purchases"
            setOnClickListener { model.restore() }
        }
        column.addView(restore, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        if (Build.VERSION.SDK_INT >= 35) {
            column.setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(dp(16) + insets.systemWindowInsetLeft, dp(8) + insets.systemWindowInsetTop, dp(16) + insets.systemWindowInsetRight, dp(24) + insets.systemWindowInsetBottom)
                insets
            }
        }
        return ScrollView(this).apply { addView(column) }
    }

    private fun render(model: PaywallModel) {
        val state = model.state
        if (state is PaywallState.Closed) {
            finish()
            return
        }
        val busy = model.isBusy
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        message.text = (state as? PaywallState.Failed)?.message.orEmpty()
        message.visibility = if (message.text.isEmpty()) View.GONE else View.VISIBLE
        buyButtons.values.forEach { it.isEnabled = !busy }
        restore.isEnabled = !busy
        close.isEnabled = !busy
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (bound?.isBusy != true) bound?.dismiss()
    }

    override fun onDestroy() {
        bound?.let {
            if (it.activity === this) {
                it.activity = null
                it.onChange = null
            }
            if (isFinishing) it.dismiss()
        }
        super.onDestroy()
    }

    private fun text(value: String, appearance: Int) = TextView(this).apply {
        text = value
        setTextAppearance(appearance)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        @Volatile
        var model: PaywallModel? = null
    }
}
