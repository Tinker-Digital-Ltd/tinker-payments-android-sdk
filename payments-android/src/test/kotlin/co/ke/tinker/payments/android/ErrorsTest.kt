package co.ke.tinker.payments.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorsTest {
    @Test
    fun apiErrorsSayWhatToDoAndCarryTheRequestId() {
        val e = ApiError(409, "TRANSACTION_ALREADY_CLAIMED", "Claimed", "req_1", 12)
        assertEquals("Claimed To fix: This purchase belongs to another customer. Call restorePurchases(). (HTTP 409, TRANSACTION_ALREADY_CLAIMED, request ID req_1)", e.message)
        assertEquals(12L, e.retryAfter)
    }

    @Test
    fun a429WithoutACodeGetsTheRateLimitHintAndUnknownCodesGetNone() {
        assertTrue(ApiError(429, null, "Slow").message!!.contains("Wait a minute"))
        assertEquals("Boom (HTTP 500, WEIRD)", ApiError(500, "WEIRD", "Boom").message)
    }

    @Test
    fun fileStorePersistsAndRemovesValues() {
        val file = java.io.File.createTempFile("tinker", ".json").also { it.delete() }
        try {
            val store = FileStore(file)
            store.put("a", "1")
            store.put("b", "2")
            store.put("b", null)
            val reopened = FileStore(file)
            assertEquals("1", reopened.get("a"))
            assertEquals(null, reopened.get("b"))
        } finally {
            file.delete()
        }
    }
}
