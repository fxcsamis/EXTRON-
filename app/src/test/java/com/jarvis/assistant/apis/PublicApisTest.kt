package com.jarvis.assistant.apis

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicApisTest {
    @Test fun baseDomainKeepsLastTwoLabels() {
        assertEquals("nasa.gov", PublicApis.baseDomain("api.nasa.gov"))
        assertEquals("wikipedia.org", PublicApis.baseDomain("en.wikipedia.org"))
    }

    @Test fun baseDomainHandlesCountryDomains() =
        assertEquals("example.com.bd", PublicApis.baseDomain("api.example.com.bd"))

    @Test fun templateIsFilledAndEncoded() {
        val (url, missing) = PublicApis.fillTemplate("https://x.test/a/{name}?q={q}", mapOf("name" to "New York", "q" to "a&b"))
        assertEquals("https://x.test/a/New%20York?q=a%26b", url)
        assertTrue(missing.isEmpty())
    }

    @Test fun missingParametersAreReported() {
        val (url, missing) = PublicApis.fillTemplate("https://x.test/{lat}/{lon}", mapOf("lat" to "1"))
        assertNull(url)
        assertEquals(listOf("lon"), missing)
    }

    @Test fun everyRecipeIsHttpsAndItsPlaceholdersAreDeclared() {
        for (r in PublicApis.RECIPES) {
            assertTrue("${r.id} must be https", r.template.startsWith("https://"))
            val used = Regex("\\{(\\w+)\\}").findAll(r.template).map { it.groupValues[1] }.toSet()
            assertEquals("${r.id} params", used, r.params.toSet())
        }
    }

    @Test fun recipeIdsAreUnique() =
        assertEquals(PublicApis.RECIPES.size, PublicApis.RECIPES.map { it.id }.toSet().size)

    @Test fun objectArgumentAcceptsJsonText() {
        val o = PublicApis.objArg(JSONObject().put("params", "{\"lat\":\"1\"}"), "params")
        assertNotNull(o)
        assertEquals("1", o!!.optString("lat"))
    }

    @Test fun badJsonTextGivesNull() =
        assertNull(PublicApis.objArg(JSONObject().put("params", "not json"), "params"))
}
