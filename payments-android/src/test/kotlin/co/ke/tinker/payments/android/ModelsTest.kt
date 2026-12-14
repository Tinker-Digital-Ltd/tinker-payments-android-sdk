package co.ke.tinker.payments.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelsTest {
    private fun examples(): List<Pair<String, JSONObject>> =
        File(javaClass.getResource("/examples")!!.toURI()).listFiles()!!.sortedBy { it.name }
            .map { it.name to JSONObject(it.readText()).getJSONObject("data") }

    private fun assertContains(expected: Any?, actual: Any?, path: String) {
        when (expected) {
            is Map<*, *> -> {
                val map = actual as? Map<*, *> ?: fail("$path is not an object")
                expected.forEach { (key, value) ->
                    assertTrue("$path.$key is missing", map.containsKey(key))
                    assertContains(value, map[key], "$path.$key")
                }
            }
            is List<*> -> {
                val list = actual as? List<*> ?: fail("$path is not a list")
                assertEquals("$path size", expected.size, list.size)
                expected.indices.forEach { assertContains(expected[it], list[it], "$path[$it]") }
            }
            is Number -> assertEquals(path, expected.toDouble(), (actual as Number).toDouble(), 0.0)
            else -> assertEquals(path, expected, actual)
        }
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)

    private fun assertPlain(value: Any?, path: String = "root") {
        assertFalse("$path is a JSON object", value is JSONObject || value is JSONArray || value === JSONObject.NULL)
        if (value is Map<*, *>) value.forEach { (k, v) -> assertPlain(v, "$path.$k") }
        if (value is List<*>) value.forEachIndexed { i, v -> assertPlain(v, "$path[$i]") }
    }

    @Test
    fun noBackendFieldIsDroppedFromTheModelsOfTheRealExamples() = runTest {
        val seen = mutableSetOf<String>()
        for ((name, data) in examples()) {
            val expected = plain(data)
            val json: Map<String, Any?>? = when {
                data.has("external_customer_id") -> parseCustomerInfo(data).toJson().also { seen += "customer" }
                data.has("is_active") && data.has("identifier") -> parseEntitlement(data).toJson().also { seen += "entitlement" }
                data.has("offerings") -> {
                    val h = Harness(eagerScope())
                    h.transport.on("GET client/offerings", 200, JSONObject().put("success", true).put("data", data).toString())
                    h.core.offerings().toJson().also { seen += "offerings" }
                }
                data.has("methods") -> {
                    val methods = data.getJSONArray("methods")
                    mapOf("methods" to List(methods.length()) { parsePaymentMethod(methods.getJSONObject(it)).toJson() }).also { seen += "methods" }
                }
                else -> null
            }
            if (json != null) {
                assertContains(expected, json, name)
                assertPlain(json, name)
            }
        }
        assertEquals(setOf("customer", "entitlement", "offerings", "methods"), seen)
    }

    @Test
    fun productsKeepDigitalAndDefaultItToTrue() {
        val raw = JSONObject(fixture("offerings.json")).getJSONObject("data").getJSONArray("offerings").getJSONObject(0)
            .getJSONArray("packages").getJSONObject(0).getJSONObject("product")
        assertTrue(parseProduct(raw).digital)
        assertFalse(parseProduct(JSONObject(raw.toString()).put("digital", false)).digital)
        assertEquals(false, parseProduct(JSONObject(raw.toString()).put("digital", false)).toJson()["digital"])
        assertEquals(mapOf("PLAY_STORE" to "pro:monthly"), parseProduct(raw).storeProductIds)
        assertNull(parseProduct(raw).productType)
        assertFalse(parseProduct(raw).toJson().containsKey("product_type"))
    }

    @Test
    fun packagesCarryThePlayPriceAndAvailabilityInsteadOfProductDetails() = runTest {
        val h = Harness(eagerScope())
        h.billing.available = playCatalog()
        val packages = h.core.offerings().toJson().let { it["offerings"] as List<*> }.let { (it[0] as Map<*, *>)["packages"] as List<*> }
        val monthly = packages.first { (it as Map<*, *>)["identifier"] == "monthly" } as Map<*, *>
        val webOnly = packages.first { (it as Map<*, *>)["identifier"] == "web_only" } as Map<*, *>
        assertEquals("KES 50.00", monthly["store_price"])
        assertEquals(true, monthly["is_available"])
        assertEquals("default", monthly["offering_identifier"])
        assertNull(webOnly["store_price"])
        assertEquals(false, webOnly["is_available"])
        assertFalse(monthly.containsKey("product_details"))
    }

    @Test
    fun nestedAttributesAndMetadataBecomePlainValues() {
        val data = JSONObject(fixture("customer_pro.json")).getJSONObject("data")
        data.put("attributes", JSONObject().put("tags", JSONArray().put("a").put(JSONObject().put("k", JSONObject.NULL))).put("deep", JSONObject().put("n", 1)))
        val json = parseCustomerInfo(data).toJson()
        assertPlain(json)
        assertEquals(mapOf("tags" to listOf("a", mapOf("k" to null)), "deep" to mapOf("n" to 1)), json["attributes"])
    }
}
