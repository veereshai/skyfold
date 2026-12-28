package ai.skyfold.app

import ai.skyfold.core.ModelGrammar
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Talks to llama-server running on the phone (OpenAI-compatible chat endpoint).
 *
 * Speed trick from the original build: the system prompt is identical on every step, so we pin
 * agent steps to one server slot with cache_prompt on. llama-server then reuses the cached
 * prefix and only processes the new text and screenshot.
 */
class LlamaClient(private val baseUrl: () -> String) {

    class Reply(
        val text: String,
        val promptTokens: Int?,
        val cachedTokens: Int?,
        val ms: Long,
        val finishReason: String?,
        /** Prompt processing time (includes encoding the screenshot). */
        val promptMs: Double?,
        val generatedTokens: Int?,
        val generateMs: Double?,
    ) {
        /** One line saying where the time went, for the activity log. */
        fun timing(): String {
            fun f(d: Double?) = d?.let { "%.0f".format(it) } ?: "?"
            val tps = if (generatedTokens != null && generateMs != null && generateMs > 0) "%.1f".format(generatedTokens * 1000 / generateMs) else "?"
            return "total ${ms}ms | prompt ${promptTokens ?: "?"} tok (${cachedTokens ?: 0} cached) ${f(promptMs)}ms | " +
                "generate ${generatedTokens ?: "?"} tok ${f(generateMs)}ms ($tps tok/s) | finish=$finishReason"
        }
    }

    suspend fun health(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val c = open("/health", "GET")
            c.responseCode == 200
        }.getOrDefault(false)
    }

    suspend fun chat(
        system: String,
        userText: String,
        jpeg: ByteArray?,
        slot: Int,
        thinking: Boolean,
        maxTokens: Int = 512,
        /** What the model may write. Null for free text. */
        grammar: String? = ModelGrammar.forStep(thinking),
        /** Gets everything written so far, each time there's more. Called on a background thread. */
        onText: (String) -> Unit = {},
    ): Reply = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            putJsonArray("messages") {
                addJsonObject { put("role", "system"); put("content", system) }
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject { put("type", "text"); put("text", userText) }
                        if (jpeg != null) addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP))
                            }
                        }
                    }
                }
            }
            put("temperature", 0)
            put("max_tokens", maxTokens)
            put("cache_prompt", true)
            put("stream", true)
            putJsonObject("stream_options") { put("include_usage", true) }
            put("id_slot", slot)
            putJsonObject("chat_template_kwargs") { put("enable_thinking", thinking) }
            put("reasoning_format", "none") // give us exactly what the model wrote
            if (grammar != null) put("grammar", grammar)
        }
        val t0 = System.nanoTime()
        val c = open("/v1/chat/completions", "POST")
        // Blocking reads ignore cancellation, so hang up when "stop" cancels us. The server then
        // drops the step too, instead of making the next command wait for it.
        val hangUp = launch { try { awaitCancellation() } finally { c.disconnect() } }
        val content = StringBuilder()
        var finish: String? = null
        var usage: JsonObject? = null
        var timings: JsonObject? = null
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) {
                val text = c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("model server returned $code: ${text.take(300)}")
            }
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty() || data == line.trim() || data == "[DONE]") continue
                    val chunk = Json.parseToJsonElement(data).jsonObject
                    chunk["error"]?.let { throw IllegalStateException("model server returned an error: ${it.toString().take(300)}") }
                    (chunk["usage"] as? JsonObject)?.let { usage = it }
                    (chunk["timings"] as? JsonObject)?.let { timings = it }
                    val choice = chunk["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                    choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.let { finish = it }
                    val more = (choice["delta"] as? JsonObject)?.get("content")?.jsonPrimitive?.contentOrNull
                    if (!more.isNullOrEmpty()) onText(content.append(more).toString())
                }
            }
        } catch (e: IOException) {
            ensureActive() // stopped on purpose: report a cancellation, not a network error
            throw e
        } finally {
            hangUp.cancel()
        }
        // A dropped connection can also end the stream quietly. Half an answer must not be acted on.
        if (finish == null) throw IOException("the model server stopped in the middle of an answer")
        fun num(o: JsonObject?, k: String) = o?.get(k)?.jsonPrimitive?.contentOrNull
        Reply(
            text = content.toString(),
            promptTokens = num(usage, "prompt_tokens")?.toIntOrNull(),
            cachedTokens = num(timings, "cache_n")?.toIntOrNull(),
            ms = (System.nanoTime() - t0) / 1_000_000,
            finishReason = finish,
            promptMs = num(timings, "prompt_ms")?.toDoubleOrNull(),
            generatedTokens = num(timings, "predicted_n")?.toIntOrNull(),
            generateMs = num(timings, "predicted_ms")?.toDoubleOrNull(),
        )
    }

    private fun open(path: String, method: String): HttpURLConnection =
        (URL(baseUrl().trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3_000
            readTimeout = 120_000
            if (method == "POST") {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
}
