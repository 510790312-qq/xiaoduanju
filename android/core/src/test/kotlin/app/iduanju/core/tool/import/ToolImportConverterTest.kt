package app.iduanju.core.tool.import

import app.iduanju.core.tool.ToolMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolImportConverterTest {
    @Test
    fun openApiProducesRecipeWithPathAndQueryInputs() {
        val catalog = OpenApiConverter.convert(Fixtures.openApi())
        val tool = catalog.tools.single()
        assertEquals(ToolMode.RECIPE, tool.mode)
        assertTrue(tool.recipe!!.toString().contains("petId"))
        assertTrue(tool.recipe.toString().contains("verbose"))
    }

    @Test
    fun graphQlMutationRequiresExplicitAction() {
        val catalog = GraphQlConverter.convert(Fixtures.graphQl(), "https://example.com/graphql")
        val tool = catalog.tools.first { it.name == "createItem" }
        assertTrue(tool.recipe!!.getBoolean("confirmationRequired"))
        assertTrue(catalog.tools.any { it.name == "items" })
    }

    @Test
    fun openApiYamlUsesSameConverter() {
        val yaml = """openapi: 3.0.0
servers: [{url: https://example.com}]
paths:
  /ping:
    get:
      operationId: ping
      responses: {'200': {description: ok}}
"""
        assertEquals("ping", OpenApiConverter.convertYaml(yaml).tools.single().name)
    }

    private object Fixtures {
        fun openApi() = org.json.JSONObject(text("openapi.json"))
        fun graphQl() = org.json.JSONObject(text("graphql-schema.json"))
        fun text(name: String) = requireNotNull(ToolImportConverterTest::class.java.getResourceAsStream("/$name")).bufferedReader().readText()
    }
}
