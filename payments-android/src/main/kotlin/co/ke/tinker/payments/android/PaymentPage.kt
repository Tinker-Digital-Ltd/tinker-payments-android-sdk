package co.ke.tinker.payments.android

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.lang.ref.WeakReference

internal interface PageSession {
    val returned: Deferred<Unit>

    fun finish()
}

internal interface PaymentPage {
    fun open(activity: Activity, url: String): PageSession
}

internal class CustomTabPage : PaymentPage {
    override fun open(activity: Activity, url: String): PageSession {
        val returned = CompletableDeferred<Unit>()
        val application = activity.application
        val screen = activity.javaClass
        var current = WeakReference(activity)
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            var left = false
            override fun onActivityPaused(a: Activity) {
                if (a.javaClass == screen) left = true
            }

            override fun onActivityResumed(a: Activity) {
                if (a.javaClass != screen) return
                current = WeakReference(a)
                if (left) returned.complete(Unit)
            }

            override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        }
        application.registerActivityLifecycleCallbacks(callbacks)
        val uri = Uri.parse(url)
        try {
            CustomTabsIntent.Builder().build().launchUrl(activity, uri)
        } catch (e: ActivityNotFoundException) {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
        return object : PageSession {
            override val returned = returned

            override fun finish() {
                application.unregisterActivityLifecycleCallbacks(callbacks)
                if (!returned.isCompleted) {
                    try {
                        current.get()?.let { it.startActivity(Intent(it, screen).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
                    } catch (e: RuntimeException) {
                        // The system may refuse to start an activity from the background; the customer returns by hand.
                    }
                }
                current.clear()
            }
        }
    }
}
