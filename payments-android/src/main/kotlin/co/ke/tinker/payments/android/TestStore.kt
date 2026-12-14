package co.ke.tinker.payments.android

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

internal enum class TestChoice { PURCHASE, FAIL, CANCEL }

internal interface TestStoreDialog {
    suspend fun ask(activity: Activity, productName: String, price: String): TestChoice
}

internal class AlertTestStoreDialog : TestStoreDialog {
    override suspend fun ask(activity: Activity, productName: String, price: String): TestChoice =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val dialog = AlertDialog.Builder(activity)
                    .setTitle("Test purchase")
                    .setMessage("$productName, $price\n\nThis is Tinker's test store. No money moves.")
                    .setPositiveButton("Purchase") { _, _ -> if (continuation.isActive) continuation.resume(TestChoice.PURCHASE) }
                    .setNeutralButton("Fail") { _, _ -> if (continuation.isActive) continuation.resume(TestChoice.FAIL) }
                    .setNegativeButton("Cancel") { _, _ -> if (continuation.isActive) continuation.resume(TestChoice.CANCEL) }
                    .setOnDismissListener { if (continuation.isActive) continuation.resume(TestChoice.CANCEL) }
                    .create()
                continuation.invokeOnCancellation { dialog.dismiss() }
                dialog.show()
            }
        }
}
