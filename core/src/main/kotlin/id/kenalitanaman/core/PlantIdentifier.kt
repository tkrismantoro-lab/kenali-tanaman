package id.kenalitanaman.core

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Kesalahan identifikasi dengan pesan yang siap ditampilkan ke pengguna. */
class PlantIdentificationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Hasil identifikasi: data terurai plus JSON mentahnya (untuk disimpan ke riwayat). */
data class IdentificationResult(val info: PlantInfo, val rawJson: String)

/**
 * Mengirim foto tanaman ke Gemini (Google AI Studio API) dan mengembalikan identifikasi beserta
 * panduan perawatan. Pemanggilan bersifat blocking; jalankan di thread latar belakang.
 *
 * Bila model sibuk (HTTP 5xx), macet, atau tidak tersedia (404), model berikutnya di [models] dicoba.
 */
class PlantIdentifier(
    private val apiKey: String,
    private val models: List<String> = DEFAULT_MODELS,
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    private val http: OkHttpClient = defaultHttpClient(),
    /** Setelah sekian detik tidak ada model baru yang dicoba, supaya pengguna tidak menunggu lama. */
    private val totalBudgetSeconds: Long = 40,
) {
    fun identify(jpegBytes: ByteArray): IdentificationResult {
        val base64 = Base64.getEncoder().encodeToString(jpegBytes)
        return try {
            identifyWith(mapper.writeValueAsString(buildRequest(base64, minimalThinking = true)))
        } catch (e: ThinkingRejected) {
            identifyWith(mapper.writeValueAsString(buildRequest(base64, minimalThinking = false)))
        }
    }

    /** Server menolak pengaturan thinkingConfig; ulangi tanpa pengaturan itu. */
    private class ThinkingRejected : Exception()

    private fun identifyWith(body: String): IdentificationResult {
        val started = System.nanoTime()
        val attempts = mutableListOf<String>()
        var lastError: ModelUnavailable? = null
        for (model in models) {
            if (attempts.isNotEmpty() && secondsSince(started) >= totalBudgetSeconds) break
            val t0 = System.nanoTime()
            val json = try {
                call(model, body)
            } catch (e: ModelUnavailable) {
                attempts += "${shortName(model)}: ${e.detail} (${secondsSince(t0)} dtk)"
                lastError = e
                continue
            }
            val info = try {
                PlantInfo.fromJson(json)
            } catch (e: Exception) {
                throw PlantIdentificationException("Jawaban tidak dapat dibaca. Silakan coba lagi.", e)
            }
            return IdentificationResult(info, json)
        }
        val headline = lastError?.userMessage ?: "Layanan AI sedang sibuk. Coba lagi nanti."
        throw PlantIdentificationException(
            headline + "\n\nRincian (untuk pengembang):\n" + attempts.joinToString("\n"),
            lastError,
        )
    }

    /** Model ini tidak bisa menjawab sekarang; coba model berikutnya. */
    private class ModelUnavailable(val userMessage: String, val detail: String, cause: Throwable? = null) :
        Exception(userMessage, cause)

    /** Tahap terakhir yang dicapai sebuah panggilan, untuk rincian bila gagal. */
    private class Phase : EventListener() {
        @Volatile var name = "mencari server"
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            name = "menyambung ke ${inetSocketAddress.address?.hostAddress ?: "server"}"
        }
        override fun secureConnectStart(call: Call) { name = "membuka koneksi aman" }
        override fun requestBodyStart(call: Call) { name = "mengirim foto" }
        override fun requestBodyEnd(call: Call, byteCount: Long) { name = "menunggu jawaban (${byteCount / 1024} KB terkirim)" }
        override fun responseHeadersStart(call: Call) { name = "menerima jawaban" }
    }

    private fun call(model: String, body: String): String {
        val request = Request.Builder()
            .url("$baseUrl/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toRequestBody(JSON))
            .build()

        val phase = Phase()
        val client = http.newBuilder().eventListener(phase).build()
        val (code, text) = try {
            client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
        } catch (e: InterruptedIOException) {
            throw ModelUnavailable("Layanan AI terlalu lama menjawab. Coba lagi.", "macet saat ${phase.name}", e)
        } catch (e: IOException) {
            throw ModelUnavailable(
                "Tidak dapat terhubung ke Gemini. Periksa koneksi internet Anda.",
                "gagal saat ${phase.name}: ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}",
                e,
            )
        }

        if (code !in 200..299) {
            val error = runCatching { mapper.readTree(text).path("error") }.getOrNull()
            val status = error?.path("status")?.asText("").orEmpty()
            val message = error?.path("message")?.asText("").orEmpty()
            when {
                code == 400 && message.contains("thinking", ignoreCase = true) ->
                    throw ThinkingRejected()
                code == 400 && (status == "INVALID_ARGUMENT" && message.contains("API key", ignoreCase = true)) ->
                    throw PlantIdentificationException("API key tidak valid. Periksa kembali di Pengaturan.")
                code == 401 || code == 403 ->
                    throw PlantIdentificationException("API key tidak valid atau tidak punya izin. Periksa di Pengaturan.")
                code == 429 ->
                    throw PlantIdentificationException(
                        "Kuota gratis Gemini sedang habis. Tunggu sebentar (atau besok) lalu coba lagi.",
                    )
                code == 404 || code >= 500 ->
                    throw ModelUnavailable("Layanan AI sedang sibuk. Coba lagi nanti.", "HTTP $code $status")
                else ->
                    throw PlantIdentificationException("Layanan AI menolak permintaan (kode $code). Coba lagi nanti.")
            }
        }

        val root = mapper.readTree(text)
        if (root.path("promptFeedback").path("blockReason").asText("").isNotEmpty()) {
            throw PlantIdentificationException("Foto ini tidak dapat dianalisis. Coba foto lain.")
        }
        val candidate = root.path("candidates").path(0)
        val answer = candidate.path("content").path("parts")
            .filterNot { it.path("thought").asBoolean(false) }
            .joinToString("") { it.path("text").asText("") }
        if (answer.isBlank()) {
            when (candidate.path("finishReason").asText("")) {
                "MAX_TOKENS" -> throw PlantIdentificationException("Jawaban terpotong. Silakan coba lagi.")
                "SAFETY", "PROHIBITED_CONTENT", "OTHER" ->
                    throw PlantIdentificationException("Foto ini tidak dapat dianalisis. Coba foto lain.")
                else -> throw PlantIdentificationException("Tidak ada jawaban dari layanan AI. Silakan coba lagi.")
            }
        }
        return answer
    }

    internal fun buildRequest(base64Jpeg: String, minimalThinking: Boolean = true): Map<String, Any> = mapOf(
        "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to SYSTEM_PROMPT))),
        "contents" to listOf(
            mapOf(
                "role" to "user",
                "parts" to listOf(
                    mapOf("inlineData" to mapOf("mimeType" to "image/jpeg", "data" to base64Jpeg)),
                    mapOf("text" to USER_PROMPT),
                ),
            ),
        ),
        "generationConfig" to buildMap {
            put("responseMimeType", "application/json")
            put("responseSchema", toGeminiSchema(PlantSchema.root))
            put("maxOutputTokens", 8192)
            // Tanpa ini Gemini "berpikir" dulu dan bisa butuh lebih dari satu menit. Dengan "minimal"
            // jawaban foto tanaman keluar dalam beberapa detik dengan akurasi yang sama
            // (pengalaman yang sama di Teman Kebun).
            if (minimalThinking) put("thinkingConfig", mapOf("thinkingLevel" to "minimal"))
        },
    )

    companion object {
        /**
         * Model ringan dulu: di uji Teman Kebun (30 Nov 2026) ia menjawab foto tanaman dalam sekitar
         * 2 detik dengan hasil benar. Sisanya cadangan bila sibuk, macet, atau tidak tersedia.
         */
        val DEFAULT_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.6-flash", "gemini-flash-lite-latest")

        private fun secondsSince(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000_000

        private fun shortName(model: String) = model.removePrefix("gemini-")

        private val mapper = ObjectMapper()
        private val JSON = "application/json; charset=utf-8".toMediaType()

        private fun defaultHttpClient() = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            // Batas per model: bila macet, langsung pindah ke model cadangan.
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

        /**
         * Gemini memakai subset OpenAPI: tipe ditulis huruf besar dan tidak mengenal
         * additionalProperties. Urutan properti dipertahankan lewat propertyOrdering.
         */
        @Suppress("UNCHECKED_CAST")
        internal fun toGeminiSchema(schema: Map<String, Any>): Map<String, Any> {
            val out = linkedMapOf<String, Any>()
            for ((key, value) in schema) {
                when (key) {
                    "additionalProperties" -> Unit
                    "type" -> out[key] = (value as String).uppercase()
                    "items" -> out[key] = toGeminiSchema(value as Map<String, Any>)
                    "properties" -> {
                        val props = value as Map<String, Map<String, Any>>
                        out[key] = props.mapValuesTo(linkedMapOf()) { toGeminiSchema(it.value) }
                        out["propertyOrdering"] = props.keys.toList()
                    }
                    else -> out[key] = value
                }
            }
            return out
        }

        private const val SYSTEM_PROMPT =
            "Kamu adalah ahli botani dan hortikultura yang membantu pengguna aplikasi pengenal tanaman " +
                "di Indonesia. Pengguna adalah penghobi tanaman, bukan ahli, jadi gunakan Bahasa Indonesia " +
                "yang jelas dan praktis. Sesuaikan saran perawatan dengan iklim tropis Indonesia kecuali " +
                "tanamannya jelas membutuhkan kondisi lain. Jujurlah soal ketidakpastian: bila foto kurang " +
                "jelas atau ada beberapa spesies yang mirip, pilih kandidat paling mungkin, turunkan tingkat " +
                "keyakinan, dan sebutkan kemungkinan lain di deskripsi. Informasi toksisitas menyangkut " +
                "keselamatan, jadi jangan menyatakan tanaman aman bila kamu tidak yakin."

        private const val USER_PROMPT =
            "Identifikasi tanaman pada foto ini, lalu berikan panduan perawatan dan informasi lengkapnya. " +
                "Jika foto tidak menampilkan tanaman, isi is_plant dengan false, jelaskan singkat di " +
                "description apa yang terlihat, dan kosongkan field lainnya."
    }
}
