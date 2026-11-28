package com.jarvis.assistant.automation.tools

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArkitakToolCatalogSchemaTest {

    private val allowedTypes = setOf("OBJECT", "STRING", "NUMBER", "INTEGER", "BOOLEAN", "ARRAY")

    @Test
    fun allToolDeclarationsHaveValidUniqueNamesAndValidArrayItemsSchemas() {
        val declarations = ArkitakToolCatalog.allDeclarations()
        assertTrue("Expected non-empty ARKITAK tool catalog", declarations.isNotEmpty())

        val seenNames = HashSet<String>()
        for (decl in declarations) {
            val name = decl.optString("name", "").trim()
            assertTrue("Tool declaration must have non-blank name: $decl", name.isNotBlank())
            assertTrue("Duplicate tool name in catalog: $name", seenNames.add(name))
            assertTrue("Tool '$name' must have a non-blank description", decl.optString("description", "").isNotBlank())

            val params = decl.optJSONObject("parameters")
            if (params != null) {
                validateSchemaNode(toolName = name, path = "parameters", node = params)
            }
        }
    }

    private fun validateSchemaNode(toolName: String, path: String, node: JSONObject) {
        val type = node.optString("type", "").trim()
        assertTrue("Tool '$toolName' at '$path' has invalid/missing type: '$type'", type in allowedTypes)

        when (type) {
            "ARRAY" -> {
                val items = node.optJSONObject("items")
                assertNotNull("Tool '$toolName' ARRAY field '$path' is missing required 'items' schema", items)
                validateSchemaNode(toolName, "$path.items", items!!)
            }
            "OBJECT" -> {
                val props = node.optJSONObject("properties")
                if (props != null) {
                    val propNames = props.keys().asSequence().toSet()
                    val requiredArr: JSONArray? = node.optJSONArray("required")
                    if (requiredArr != null) {
                        for (i in 0 until requiredArr.length()) {
                            val reqName = requiredArr.optString(i, "")
                            assertFalse("Tool '$toolName' at '$path' has blank required entry", reqName.isBlank())
                            assertTrue(
                                "Tool '$toolName' at '$path' requires '$reqName' which is missing from properties",
                                reqName in propNames
                            )
                        }
                    }
                    for (key in propNames) {
                        val propObj = props.optJSONObject(key)
                        assertNotNull("Tool '$toolName' property '$path.$key' must be a JSONObject", propObj)
                        validateSchemaNode(toolName, "$path.$key", propObj!!)
                    }
                }
            }
        }
    }
}
