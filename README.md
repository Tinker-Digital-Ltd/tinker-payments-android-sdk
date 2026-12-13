# Tinker Payments Android SDK

Sell in-app purchases with Google Play Billing. The SDK reports each purchase to Tinker, which verifies it, acknowledges it with Google and returns the customer's entitlements. No server code needed.

Requires Android 6.0 (minSdk 23). The Play billing permission comes from the SDK, so your manifest needs no change.

## Install

```kotlin
repositories { mavenLocal(); mavenCentral(); google() }

dependencies {
    implementation("co.ke.tinker:payments-android:0.1.0")
}
```

Version 0.1.0 is published to Maven local only: clone `https://github.com/Tinker-Digital-Ltd/tinker-payments-android-sdk` and run `./gradlew :payments-android:publishToMavenLocal`.

## Quick start

```kotlin
Tinker.configure(this, "pk_test_...")                                       // Application.onCreate
val offerings = Tinker.offerings()                                          // show prices
val result = Tinker.purchase(activity, offerings.current!!.packages.first())
if (Tinker.isEntitled("pro")) unlock()
```

`pk_test_` keys use the sandbox API, `pk_live_` keys the live API. To use a local backend, pass `baseUrl`, for example `http://10.0.2.2:8080` from an emulator (the app must allow cleartext HTTP for it).

## Identifying customers

Without a login, each install is an anonymous customer. To tie purchases to your own users, sign a customer token on your server and:

```kotlin
Tinker.logIn(token)   // merges the anonymous customer into this one
Tinker.logOut()       // starts a new anonymous customer
```

Call `logIn` again at each app start, since tokens expire. Or pass a provider, which the SDK calls again once when Tinker answers 401, before retrying the request:

```kotlin
Tinker.logIn { myServer.fetchCustomerToken() }
```
 Call `logOut` before logging in another user. `Tinker.setAttributes(mapOf("plan_hint" to "annual"))` stores attributes on a customer that has a token.

## Reading access

```kotlin
Tinker.customerInfo()          // last known value when offline
Tinker.entitlement("pro")
Tinker.isEntitled("pro")
Tinker.customerInfoUpdates     // Flow: also fires for renewals and purchases made outside purchase()
```

## Purchases

```kotlin
when (val result = Tinker.purchase(activity, pkg)) {
    is PurchaseResult.Success -> unlock(result.customerInfo)
    PurchaseResult.UserCancelled -> Unit
    PurchaseResult.Pending -> showPendingMessage()
}
```

`Success` is returned only after Tinker has verified the purchase. A `Pending` purchase (for example cash payment) is recorded and grants nothing until it completes; the SDK then picks it up on its own. Each package has `isAvailable`, `formattedPrice` (Play's price) and `productDetails`. A package Play did not return is still listed with `isAvailable == false`.

Do not acknowledge or consume purchases yourself: Tinker does it.

### Upgrades and downgrades

```kotlin
Tinker.purchase(activity, annualPackage, replacing = monthlyPackage, replacementMode = ReplacementMode.CHARGE_PRORATED_PRICE)
```

### Restoring

```kotlin
val info = Tinker.restorePurchases()
```

Sends the purchases Play lists for the signed-in Google account to Tinker.

### Purchases completed outside the call

The SDK listens for Play purchase updates and, each time it connects to Play, reports every purchase that is not acknowledged yet. This covers renewals, pending purchases that completed, and flows interrupted by an app kill or a failed network call.

## Errors

All errors extend `TinkerError` and say what to do:

| Error | When |
| --- | --- |
| `NotConfiguredError` | `configure` was not called |
| `NetworkError` | Tinker unreachable; safe to retry |
| `ApiError` | Tinker refused: `httpStatus`, `code` (for example `STORE_PRODUCT_NOT_FOUND`), `message`, `requestId` |
| `BillingUnavailableError` | Play Billing failed: `responseCode` and an explanation |
| `ProductUnavailableError` | Play did not return the product; names it and what to check |
| `NothingToReplaceError` | `replacing` names a subscription the customer does not own |

If posting a purchase fails after payment, the purchase stays unacknowledged and is reported again the next time billing connects. Google refunds unacknowledged purchases after three days.

Debug logging is on in debuggable builds and off otherwise; override with `configure(..., logLevel = LogLevel.DEBUG)`. Tokens are never logged.

## Testing

Play Billing returns products only to an app that is installed from a Play testing track (internal testing is enough) on a device with the Play Store, signed in with a licence-tester account. On a plain emulator, or with an app installed from Android Studio, offerings load but every package is `isAvailable == false`, and `purchase` throws `ProductUnavailableError`.

Steps: create the products and base plans in Play Console and make them active, add them to Tinker (import them from the store), upload a build to a testing track, add your Google account as a licence tester and install from the Play link.

## Limits

- Tinker Pay payment methods and paywalls are not part of this version.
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
