package co.ke.tinker.payments.android

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ConfigurationTest {
    private val updates = MutableSharedFlow<CustomerInfo>(replay = 1)
    private val configuration = Configuration(updates)
    private val errors = mutableListOf<String>()

    private fun notConfiguredMessage(): String {
        try {
            configuration.core()
            fail()
        } catch (e: NotConfiguredError) {
            return e.message!!
        }
        return ""
    }

    @Test
    fun anInvalidKeyDoesNotThrowButEveryLaterCallFails() = runTest {
        var created = 0
        configuration.configure("sk_secret", { errors += it }) { created++; Harness(eagerScope()).core }
        assertEquals(0, created)
        val message = notConfiguredMessage()
        assertTrue(message.contains("public key is invalid"))
        assertTrue(message.contains("pk_test_"))
        assertEquals(listOf(message), errors)
    }

    @Test
    fun theSameKeyIsANoOp() = runTest {
        val first = Harness(eagerScope(), updates)
        var created = 0
        repeat(2) { configuration.configure("pk_test_a", {}) { created++; first.core } }
        assertEquals(1, created)
        assertSame(first.core, configuration.core())
        assertTrue(first.billing.started)
    }

    @Test
    fun anotherKeyReconfiguresAndKeepsTheListeners() = runTest {
        val first = Harness(eagerScope(), updates)
        val second = Harness(eagerScope(), updates)
        configuration.configure("pk_test_a", {}) { first.core }
        val received = mutableListOf<String>()
        val job = launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { updates.collect { received += it.externalCustomerId } }

        configuration.configure("pk_test_b", {}) { second.core }
        assertTrue(first.billing.stopped)
        assertTrue(second.billing.started)
        second.core.customerInfo()

        assertEquals(1, received.size)
        assertSame(second.core, configuration.core())
        job.cancel()
    }

    @Test
    fun aValidKeyAfterAnInvalidOneWorks() = runTest {
        val h = Harness(eagerScope(), updates)
        configuration.configure("nope", {}) { h.core }
        configuration.configure("pk_test_a", {}) { h.core }
        assertSame(h.core, configuration.core())
    }

    @Test
    fun theUpdatesFlowCanBeCollectedBeforeConfigure() = runTest {
        assertNull(withTimeoutOrNull(1_000) { Tinker.customerInfoUpdates.first() })
        try {
            Tinker.logOut()
            fail()
        } catch (e: NotConfiguredError) {
        }
    }
}
