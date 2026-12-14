# Tinker Payments Android SDK

Sell in-app purchases with Google Play Billing, or take payments through Tinker Pay (cards, mobile money, bank). The SDK reports each purchase to Tinker, which verifies it, acknowledges it with Google and returns the customer's entitlements. No server code needed.

Requires Android 6.0 (minSdk 23). The Play billing permission comes from the SDK, so your manifest needs no change.

## Install

From Maven Central:

```kotlin
repositories { google(); mavenCentral() }

dependencies {
    implementation("ke.co.tinker:payments-android:0.2.2")
}
```

Or from JitPack, which serves the same build:

```kotlin
repositories { google(); mavenCentral(); maven("https://jitpack.io") }

dependencies {
    implementation("com.github.Tinker-Digital-Ltd:tinker-payments-android-sdk:0.2.2")
}
```

To work on the SDK itself, run `./gradlew :payments-android:publishToMavenLocal` and use `co.ke.tinker:payments-android:0.2.2` with `mavenLocal()`.

## Quick start

```kotlin
Tinker.configure(this, "pk_test_...")                                       // Application.onCreate
val offerings = Tinker.offerings()                                          // show prices
val result = Tinker.purchase(activity, offerings.current!!.packages.first())
if (Tinker.isEntitled("pro")) unlock()
```

`configure` can run in `Application.onCreate` or later (a bridge may call it from JS or Dart). Calling it again with the same key, base URL and log level does nothing; a different base URL or log level rebuilds the SDK, a different key starts over with a separate customer identity. A key that does not start with `pk_` does not throw: it is logged and every later call throws `NotConfiguredError` saying the key is invalid.

`pk_test_` keys use the sandbox API, `pk_live_` keys the live API. To use a local backend, pass `baseUrl`, for example `http://10.0.2.2:8080` from an emulator (the app must allow cleartext HTTP for it).

## Identifying customers

Without a login, each install is an anonymous customer. To tie purchases to your own users, sign a customer token on your server and:

```kotlin
Tinker.logIn(token)   // merges the anonymous customer into this one
Tinker.logOut()       // starts a new anonymous customer; throws NotConfiguredError before configure
```

Call `logIn` again at each app start, since tokens expire. Or pass a provider, which the SDK calls again once when Tinker answers 401, before retrying the request:

```kotlin
Tinker.logIn { myServer.fetchCustomerToken() }
```
Call `logOut` before logging in another user. `Tinker.setAttributes(mapOf("plan_hint" to "annual"))` stores attributes on a customer that has a token.

## Reading access

```kotlin
Tinker.customerInfo()          // last known value when offline
Tinker.entitlement("pro")      // offline: from the last known value, inactive once its expiry and grace period have passed
Tinker.isEntitled("pro")
Tinker.customerInfoUpdates     // Flow: starts with the latest known info, then fires for purchases made outside purchase() and whenever customerInfo() changes
```

Play renewals keep the same purchase token, so the SDK does not see them: a renewal shows on the next `customerInfo()` call. The token, anonymous ID and last known customer info are stored in the app's no-backup folder, so Auto Backup does not copy them to another device.

## Purchases

```kotlin
when (val result = Tinker.purchase(activity, pkg)) {
    is PurchaseResult.Success -> unlock(result.customerInfo)
    PurchaseResult.UserCancelled -> Unit
    PurchaseResult.Pending -> showPendingMessage()
}
```

`Success` is returned only after Tinker has verified the purchase. A `Pending` purchase (for example cash payment) is recorded and grants nothing until it completes; the SDK then picks it up on its own. Each package has `isAvailable`, `formattedPrice` (Play's price) and `productDetails`. A package Play did not return is still listed with `isAvailable == false` (with a `pk_test_` key it is available through the test store, and `formattedPrice` is the Tinker price in the device locale's currency format).

Do not acknowledge or consume purchases yourself: Tinker does it.

### Upgrades and downgrades

```kotlin
Tinker.purchase(activity, annualPackage, replacing = monthlyPackage, replacementMode = ReplacementMode.CHARGE_PRORATED_PRICE)
```

### Restoring

```kotlin
val info = Tinker.restorePurchases()
```

Sends the purchases Play lists for the signed-in Google account to Tinker, 100 per request, and reports any that are not acknowledged yet.

### Purchases completed outside the call

The SDK listens for Play purchase updates and, each time it connects to Play, reports every purchase that is not acknowledged yet. This covers pending purchases that completed and flows interrupted by an app kill or a failed network call. A post that fails is retried in the same session after about 5 s, 30 s and 5 min, until it succeeds or `logOut` is called, and again after the next successful API call and each time the app returns to the foreground. Permanent 4xx refusals are not retried. A purchase refused because it belongs to another customer (`ACCOUNT_TOKEN_MISMATCH`, `TRANSACTION_ALREADY_CLAIMED`, `RECEIPT_ALREADY_IN_USE`) is not retried in the session; it is sent once more after the next `logIn` or `logOut` and at the next launch. Renewals are not purchases to report: they show on the next `customerInfo()`.

## For bridges (Flutter, React Native)

`toJson()` on `CustomerInfo`, `EntitlementStatus`, `CustomerOfferings`, `Offering`, `Package`, `Product` and `PaymentMethod` returns the backend's snake_case shape as plain maps and lists. A package adds `offering_identifier`, `store_price` (Play's formatted price) and `is_available`. `Tinker.packageFor(offering, identifier)` returns a package from the last loaded offerings, loading them if needed. `Tinker.customerInfoUpdates` can be collected before `configure`; it emits once configured.

## Tinker Pay

Use `purchase` for digital goods and subscriptions in the app: Google Play requires its billing for them, and Tinker refuses Tinker Pay for digital products in native apps (`UseStoreBillingError`) unless the merchant allows it in Purchase rules. Use `pay` for what Play rules allow, such as physical goods and services. The SDK never routes between the two.

Tinker Pay needs a signed-in customer (`logIn` first; anonymous customers get `LoginRequiredError`).

```kotlin
val methods = Tinker.paymentMethods("KES", country = "KE")      // both optional; `google_pay` appears only on devices that can use it
val mobileMoney = methods.first { it.method == "mobile_money" }
when (val result = Tinker.pay(activity, pkg, mobileMoney, PaymentDetails(phone = "254712345678"))) {
    is PaymentResult.Success -> unlock(result.customerInfo)
    is PaymentResult.Pending -> showPending(result.paymentId)   // still waiting; the ID is the subscription ID for a subscription
    PaymentResult.Cancelled -> Unit                              // the customer left the payment page
    is PaymentResult.Failed -> showFailed(result.status)         // failed, expired, blocked, ...
}
```

Starting a payment retries a 5xx, 408, 429, 202 or network error up to 5 times with the same idempotency key, waiting for `Retry-After` (1 to 30 s); the key is kept until the start succeeds or is refused, so a later `pay` for the same attempt reuses it, and `logIn` or `logOut` drops it. `method.fields` lists what to collect first (email, phone, name, country) and send in `PaymentDetails`. `pay` also takes a product ID instead of a package. Redirect methods (cards, bank, hosted checkout) open a Custom Tab, or the browser if there is none, and the SDK watches the payment until it is final, then brings the app back. Only `success`, `captured` and `partially_refunded` return `Success`; `authorised` (funds held, no access yet) and any status the SDK does not know count as still waiting, so the result is `Pending` if they last to the end of the wait. `failed`, `expired`, `cancelled`, `blocked`, `refunded` and `reversed` return `Failed`. Mobile money waits up to two minutes for the customer to confirm on their phone. Nothing to set up: no URL scheme or app link. An Activity that is finishing or destroyed throws `ApiError` with code `PRESENTATION_UNAVAILABLE` from `purchase`, `pay` (redirect and Google Pay), `presentPaywall` and `showManageSubscriptions`. Bringing the app back is best effort, since Android may refuse it from the background; the SDK still returns once the customer reopens the app.

Cancel a Tinker-billed subscription at period end with `Tinker.cancelSubscription(id)` (the id of a subscription payment is the subscription ID). For Play subscriptions Tinker answers `STORE_BILLED_SUBSCRIPTION`: use `Tinker.showManageSubscriptions(activity, pkg)`.

### Google Pay

Nothing to add in code or manifest: `Tinker.paymentMethods()` lists `google_pay` when the device can pay with it, and `Tinker.pay(activity, pkg, googlePay)` shows Google Pay's sheet, confirms the card with Stripe and watches the payment like any other method. Dismissing the sheet returns `Cancelled`. A card that needs 3-D Secure opens it in a Custom Tab. The result is always read from Tinker, never from the device.

Setup is on the account side: Google Pay must be enabled on the connected Stripe account. A `pk_test_` Stripe key uses Google Pay's test environment (use a physical device with a Google account and a test card); production needs Google Pay production access for your app (Integration type: Gateway) in the [Google Pay & Wallet Console](https://pay.google.com/business/console). `apple_pay` is never listed on Android; passing it to `pay` throws `WalletNotSupportedError`.

## Paywall

```kotlin
when (val result = Tinker.presentPaywall(activity)) {   // or presentPaywall(activity, offering = "default")
    is PaywallResult.Purchased -> unlock(result.customerInfo)
    is PaywallResult.Restored -> unlock(result.customerInfo)   // a restore found access this offering grants
    PaywallResult.Dismissed -> Unit                            // closed without buying
}
```

One call shows a native screen for the current offering (or the one you name): the offering's display name, a row per package that can be bought with its product name, Play's localised price and billing period, a Buy button for each, Restore purchases and Close. Set `title` and `subtitle` in the offering's metadata to show them above the packages. Buying runs `purchase`: the Play sheet, or the test-store dialog with a `pk_test_` key. A failure shows its message on the screen, which stays open for a retry; cancelling the Play sheet does too. A successful purchase or restore closes it. Restore closes only when the customer then has an active entitlement that one of the offering's products grants; otherwise the screen says nothing was found. It works for anonymous customers (no `logIn` needed), uses the system theme (light or dark), fonts and sizes, and has content descriptions on every control.

A missing or empty offering, or one with no package that can be bought, throws `ApiError` with code `OFFERING_UNAVAILABLE` before anything shows.

The screen is an SDK-owned `Activity` that the library manifest merges in; add nothing to yours. It handles rotation itself, and a recreation (dark mode, font size) re-attaches to the same paywall, so a purchase in flight is not lost. Call `presentPaywall` from a scope that outlives the caller's `Activity`, such as `viewModelScope`: cancelling the call closes the paywall.

## Errors

All errors extend `TinkerError` and say what to do:

| Error | When |
| --- | --- |
| `NotConfiguredError` | `configure` was not called |
| `NetworkError` | Tinker unreachable; safe to retry |
| `ApiError` | Tinker refused: `httpStatus`, `code` (for example `STORE_PRODUCT_NOT_FOUND`), `message` (with what to do, the HTTP status, code and request ID), `requestId`, `retryAfter` (whole seconds rounded up, from a seconds or HTTP-date `Retry-After`) |
| `BillingUnavailableError` | Play Billing failed: `responseCode` and an explanation |
| `ProductUnavailableError` | Play did not return the product; names it and what to check |
| `LoginRequiredError` | Tinker Pay was used without `logIn` |
| `UseStoreBillingError` | Tinker refused Tinker Pay for a digital product in the app; use `purchase` |
| `WalletNotSupportedError` | `apple_pay` was passed to `pay` |
| `PackageNotFoundError` | `packageFor` found no package with this identifier in the offering |
| `NothingToReplaceError` | `replacing` names a subscription the customer does not own |

If posting a purchase fails after payment, the purchase stays unacknowledged and is retried in the same session and again the next time billing connects. Google refunds unacknowledged purchases after three days.

### Test store

With a `pk_test_` key, a package Play has no product for (or any package when Play Billing cannot connect on the device, as on a plain emulator) is available, priced from its Tinker product in the device locale's currency format, and `purchase` shows a "Test purchase" dialog with Purchase, Fail and Cancel. Purchase is recorded by Tinker's sandbox and returns `Success`; no Play Console setup and no money moves. If the Play product query itself fails, packages stay unavailable (`isAvailable == false`) instead of becoming test-store packages. It works only with the sandbox; a `pk_live_` key never uses it, and a test-store package can never be bought with one.

### One sheet at a time

The payment page, the Google Pay sheet, the paywall and the test-store dialog share one slot (a purchase made inside the paywall may show the test-store dialog). Starting another while one is showing throws `ApiError` with code `PRESENTATION_IN_PROGRESS`; wait for the first call to return.

Debug logging is on in debuggable builds and off otherwise; override with `configure(..., logLevel = LogLevel.DEBUG)`; `LogLevel.ERROR` logs failures only. Tokens are never logged.

## Testing

Play Billing returns products only to an app that is installed from a Play testing track (internal testing is enough) on a device with the Play Store, signed in with a licence-tester account. With a `pk_live_` key, on a plain emulator or an app installed from Android Studio, offerings load but every package is `isAvailable == false`, and `purchase` throws `ProductUnavailableError`. With a `pk_test_` key those packages use the [test store](#test-store) instead.

Steps: create the products and base plans in Play Console and make them active, add them to Tinker (import them from the store), upload a build to a testing track, add your Google account as a licence tester and install from the Play link.

## Limits

- Play renewals are seen on the next `customerInfo()`, not pushed.
- Purchases are made with the subscription's base-plan offer; promotional offers are not selected.
- Dates in `CustomerInfo` are ISO-8601 strings.

## Licence

MIT, see `LICENSE`.

## Sample

`sample/` is a minimal app: enter a public key and optional base URL, load offerings, buy, restore. Build it with `./gradlew :sample:assembleDebug`. It needs a Play testing track install to show prices (see Testing).

## Development

```
./gradlew :payments-android:test :payments-android:assembleRelease :sample:assembleDebug
```

## Releasing

Set `sdkVersion` in `payments-android/build.gradle.kts`, merge to `main`, then push a tag with the same version. The Release workflow runs the tests and lint, builds the tag on JitPack, builds and signs the same tag for Maven Central, checks the two archives match, publishes, and checks the public archives match. A version already published is skipped. Run the workflow by hand with no tag for a dry run that publishes nothing.

Maven Central needs these secrets in the `maven-central` environment: `CENTRAL_USERNAME` and `CENTRAL_PASSWORD` (a Central Portal user token), `SIGNING_KEY` (ASCII-armored private key) and `SIGNING_PASSWORD`.
