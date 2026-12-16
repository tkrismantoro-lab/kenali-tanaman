package id.kenalitanaman.core

import com.fasterxml.jackson.databind.ObjectMapper
import kotlin.test.Test
import kotlin.test.assertFailsWith
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlantIdentifierTest {
    private val sample = """
        {"is_plant":true,"common_name":"Lidah Mertua","other_names":["Snake Plant"," "],
         "scientific_name":"Dracaena trifasciata","family":"Asparagaceae","confidence":"tinggi",
         "description":"Sukulen berdaun tegak.",
         "care":{"watering":"2 minggu sekali","light":"Teduh hingga terang","soil":"Porous",
                 "temperature_humidity":"18-32 C","fertilizer":"Sebulan sekali","pruning":"Jarang",
                 "propagation":"Stek daun"},
         "difficulty":"mudah","toxicity":"Beracun ringan bagi kucing dan anjing",
         "health_assessment":"Sehat","common_problems":["Busuk akar"],"uses":"Tanaman hias",
         "fun_facts":["Tahan kekeringan"]}
    """.trimIndent()

    @Test
    fun parsesModelJson() {
        val info = PlantInfo.fromJson(sample)
        assertTrue(info.isPlant)
        assertEquals("Lidah Mertua", info.commonName)
        assertEquals(listOf("Snake Plant"), info.otherNames)
        assertEquals("Stek daun", info.care.propagation)
        assertEquals(listOf("Busuk akar"), info.commonProblems)
    }

    @Test
    fun toleratesMissingFields() {
        val info = PlantInfo.fromJson("""{"is_plant":false,"description":"Sebuah kursi"}""")
        assertFalse(info.isPlant)
        assertEquals("", info.commonName)
        assertTrue(info.funFacts.isEmpty())
    }

    @Test
    fun buildsGeminiRequestWithImageAndSchema() {
        val request = PlantIdentifier(apiKey = "test").buildRequest("QUJD")
        val tree = ObjectMapper().readTree(ObjectMapper().writeValueAsString(request))

        val parts = tree["contents"][0]["parts"]
        assertEquals("image/jpeg", parts[0]["inlineData"]["mimeType"].asText())
        assertEquals("QUJD", parts[0]["inlineData"]["data"].asText())
        assertTrue(parts[1]["text"].asText().isNotBlank())
        assertTrue(tree["systemInstruction"]["parts"][0]["text"].asText().isNotBlank())

        val config = tree["generationConfig"]
        assertEquals("application/json", config["responseMimeType"].asText())
        assertEquals("minimal", config["thinkingConfig"]["thinkingLevel"].asText())
        val schema = config["responseSchema"]
        assertEquals("OBJECT", schema["type"].asText())
        assertFalse(schema.has("additionalProperties"))
        assertEquals(14, schema["required"].size())
        assertEquals(14, schema["propertyOrdering"].size())
        assertEquals("ARRAY", schema["properties"]["other_names"]["type"].asText())
        assertEquals("STRING", schema["properties"]["other_names"]["items"]["type"].asText())
        assertEquals(7, schema["properties"]["care"]["required"].size())
        assertFalse(schema["properties"]["care"].has("additionalProperties"))
    }

    private fun geminiAnswer(text: String): String = ObjectMapper().writeValueAsString(
        mapOf("candidates" to listOf(mapOf("content" to mapOf("parts" to listOf(mapOf("text" to text)))))),
    )

    @Test
    fun sendsKeyAndParsesAnswer() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(geminiAnswer(sample)))
            val result = PlantIdentifier("kunci-uji", baseUrl = server.url("/v1beta").toString()).identify(byteArrayOf(1, 2, 3))

            assertEquals("Lidah Mertua", result.info.commonName)
            val sent = server.takeRequest()
            assertEquals("kunci-uji", sent.getHeader("x-goog-api-key"))
            assertEquals("/v1beta/models/gemini-3.5-flash-lite:generateContent", sent.path)
        }
    }

    @Test
    fun fallsBackToNextModelWhenBusy() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"status":"UNAVAILABLE"}}"""))
            server.enqueue(MockResponse().setBody(geminiAnswer(sample)))
            val result = PlantIdentifier("k", baseUrl = server.url("/v1beta").toString()).identify(byteArrayOf(1))

            assertTrue(result.info.isPlant)
            server.takeRequest()
            assertEquals("/v1beta/models/gemini-3.6-flash:generateContent", server.takeRequest().path)
        }
    }

    @Test
    fun explainsInvalidKeyAndQuota() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(400)
                    .setBody("""{"error":{"status":"INVALID_ARGUMENT","message":"API key not valid. Please pass a valid API key."}}"""),
            )
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"status":"RESOURCE_EXHAUSTED"}}"""))
            val identifier = PlantIdentifier("k", baseUrl = server.url("/v1beta").toString())

            val invalid = assertFailsWith<PlantIdentificationException> { identifier.identify(byteArrayOf(1)) }
            assertTrue(invalid.message!!.contains("API key tidak valid"))
            val quota = assertFailsWith<PlantIdentificationException> { identifier.identify(byteArrayOf(1)) }
            assertTrue(quota.message!!.contains("Kuota"))
        }
    }

    @Test
    fun retriesWithoutThinkingConfigWhenRejected() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(400)
                    .setBody("""{"error":{"status":"INVALID_ARGUMENT","message":"Thinking level is not supported for this model."}}"""),
            )
            server.enqueue(MockResponse().setBody(geminiAnswer(sample)))
            val result = PlantIdentifier("k", baseUrl = server.url("/v1beta").toString()).identify(byteArrayOf(1))

            assertTrue(result.info.isPlant)
            assertTrue(server.takeRequest().body.readUtf8().contains("thinkingConfig"))
            assertFalse(server.takeRequest().body.readUtf8().contains("thinkingConfig"))
        }
    }

    @Test
    fun skipsToNextModelWhenOneHangs() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(geminiAnswer(sample)).setHeadersDelay(3, java.util.concurrent.TimeUnit.SECONDS))
            server.enqueue(MockResponse().setBody(geminiAnswer(sample)))
            val quick = okhttp3.OkHttpClient.Builder().callTimeout(1, java.util.concurrent.TimeUnit.SECONDS).build()
            val result = PlantIdentifier("k", baseUrl = server.url("/v1beta").toString(), http = quick).identify(byteArrayOf(1))

            assertTrue(result.info.isPlant)
            server.takeRequest()
            assertEquals("/v1beta/models/gemini-3.6-flash:generateContent", server.takeRequest().path)
        }
    }

    @Test
    fun reportsEachFailedAttempt() {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"status":"UNAVAILABLE"}}""")) }
            val e = assertFailsWith<PlantIdentificationException> {
                PlantIdentifier("k", baseUrl = server.url("/v1beta").toString()).identify(byteArrayOf(1))
            }
            val text = e.message!!
            assertTrue(text.contains("3.5-flash-lite: HTTP 503 UNAVAILABLE"), text)
            assertTrue(text.contains("3.6-flash: HTTP 503"), text)
            assertTrue(text.contains("flash-lite-latest: HTTP 503"), text)
        }
    }

    @Test
    fun namesTheStageWhereACallHangs() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(geminiAnswer(sample)).setHeadersDelay(3, java.util.concurrent.TimeUnit.SECONDS))
            val quick = okhttp3.OkHttpClient.Builder().callTimeout(1, java.util.concurrent.TimeUnit.SECONDS).build()
            val e = assertFailsWith<PlantIdentificationException> {
                PlantIdentifier("k", models = listOf("m"), baseUrl = server.url("/v1beta").toString(), http = quick)
                    .identify(byteArrayOf(1))
            }
            assertTrue(e.message!!.contains("m: macet saat menunggu jawaban"), e.message)
        }
    }
}
