package app.axiko

import app.axiko.agent.OpenApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenApiTest {
    private val yaml = """
        openapi: 3.0.3
        info:
          title: Weather
          description: |
            Forecasts by city.
            More text.
        servers:
          - url: /v{version}
            variables:
              version:
                default: "2"
        security:
          - key: []
        components:
          securitySchemes:
            key:
              type: apiKey
              in: query
              name: appid
          schemas:
            Place:
              type: object
              properties:
                city: { type: string }
                near: { ${'$'}ref: '#/components/schemas/Place' }
          parameters:
            Units:
              name: units
              in: query
              schema: { type: string, enum: [metric, imperial] }
        paths:
          /forecast/{city}:
            parameters:
              - name: city
                in: path
                required: true
                schema: { type: string }
            get:
              operationId: getForecast
              summary: Forecast for a city
              parameters:
                - ${'$'}ref: '#/components/parameters/Units'
              responses:
                '200':
                  description: The forecast
                  content:
                    application/json:
                      schema: { ${'$'}ref: '#/components/schemas/Place' }
          /places:
            post:
              summary: Save a place
              requestBody:
                content:
                  application/json:
                    schema: { ${'$'}ref: '#/components/schemas/Place' }
              responses:
                '201': { description: Saved }
    """.trimIndent()

    @Test fun readsYamlWithItsAddressKeyAndOperations() {
        val spec = OpenApi.parse(yaml)
        assertEquals("https://api.example.com/v2", OpenApi.baseUrl(spec, "https://api.example.com/openapi.yaml"))
        val auth = OpenApi.auth(spec)!!
        assertEquals("query", auth.getString("kind"))
        assertEquals("appid", auth.getString("name"))

        val all = OpenApi.listing(spec, null)
        assertEquals(2, all.length())
        assertEquals("getForecast", all.getJSONObject(0).getString("id"))
        assertEquals("POST /places", all.getJSONObject(1).getString("id"))
        assertEquals(1, OpenApi.listing(spec, "save place").length())
        assertEquals(0, OpenApi.listing(spec, "delete").length())

        val forecast = OpenApi.find(spec, "getforecast")!!
        val described = OpenApi.describe(spec, forecast)
        val params = described.getJSONArray("parameters")
        assertEquals(listOf("city", "units"), (0 until params.length()).map { params.getJSONObject(it).getString("name") })
        assertTrue(params.getJSONObject(0).getBoolean("required"))
        assertEquals("metric", params.getJSONObject(1).getJSONObject("schema").getJSONArray("enum").getString(0))
        // A schema that refers to itself stops at the name instead of going round.
        val place = described.getJSONObject("responses").getJSONObject("200").getJSONObject("schema")
        assertEquals("Place", place.getJSONObject("properties").getJSONObject("near").getString("\$ref"))

        val save = OpenApi.find(spec, "post /places")!!
        assertEquals("application/json", OpenApi.body(spec, save)!!.first)
        assertNull(OpenApi.body(spec, forecast))
    }

    @Test fun readsSwaggerTwoInJson() {
        val spec = OpenApi.parse(
            """{"swagger":"2.0","host":"api.example.org","basePath":"/base","schemes":["http","https"],
            "securityDefinitions":{"token":{"type":"apiKey","in":"header","name":"Authorization"}},
            "paths":{"/items":{"post":{"operationId":"add","parameters":[{"name":"body","in":"body","schema":{"type":"object"}},
            {"name":"limit","in":"query","type":"integer"}],"responses":{"200":{"description":"ok"}}}}}}""",
        )
        assertEquals("https://api.example.org/base", OpenApi.baseUrl(spec, null))
        assertEquals("bearer", OpenApi.auth(spec)!!.getString("kind"))
        val add = OpenApi.find(spec, "add")!!
        val described = OpenApi.describe(spec, add)
        assertEquals(1, described.getJSONArray("parameters").length())
        assertEquals("integer", described.getJSONArray("parameters").getJSONObject(0).getJSONObject("schema").getString("type"))
        assertNotNull(described.optJSONObject("body"))
    }

    @Test fun refusesWhatIsNotADescription() {
        assertFalse(runCatching { OpenApi.parse("{\"hello\": 1}") }.isSuccess)
        assertFalse(runCatching { OpenApi.parse("just: text") }.isSuccess)
    }
}
