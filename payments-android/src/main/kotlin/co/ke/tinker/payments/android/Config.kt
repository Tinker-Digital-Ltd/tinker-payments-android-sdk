package co.ke.tinker.payments.android

/** [DEBUG] logs requests and billing events (never tokens); [ERROR] logs only failures; [OFF] logs nothing. */
enum class LogLevel { DEBUG, ERROR, OFF }

private const val PRODUCTION_BASE_URL = "https://api.tinkerpayments.com"
private const val PAYWALL_BASE_URL = "https://tinkerpayments.com"
private const val SANDBOX_BASE_URL = "https://sandbox-api.tinkerpayments.com"

internal fun resolveBaseUrl(publicKey: String, baseUrl: String?): String {
    var url = baseUrl?.trim().takeUnless { it.isNullOrEmpty() }
        ?: if (publicKey.startsWith("pk_test_")) SANDBOX_BASE_URL else PRODUCTION_BASE_URL
    url = url.trimEnd('/')
    if (!url.endsWith("/v1")) url += "/v1"
    return "$url/"
}

internal fun resolvePaywallBaseUrl(paywallBaseUrl: String?): String =
    (paywallBaseUrl?.trim().takeUnless { it.isNullOrEmpty() } ?: PAYWALL_BASE_URL).trimEnd('/')
