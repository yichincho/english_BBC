package com.yichincho.englishbbc.data

import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class AiException(message: String, val httpCode: Int = 0) : Exception(message)

/** Carries an AI result together with the API-reported token usage for cost tracking. */
data class AiResult<T>(val value: T, val usage: TokenUsage)

/** [AiException.httpCode] for a reply that hit the token limit (not an HTTP status). */
const val TRUNCATED = -1

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .build()

    val JSON = "application/json; charset=utf-8".toMediaType()

    /**
     * Runs the request and returns the body, or throws an [AiException] with a short readable reason.
     * With [timeoutSec] the whole call is limited to that long, and a call that runs out of time or loses the
     * connection also becomes an [AiException], so the caller can move on instead of waiting.
     */
    fun execute(request: Request, who: String, timeoutSec: Long = 0): String {
        val call = client.newCall(request)
        if (timeoutSec <= 0) return read(call.execute(), who)
        call.timeout().timeout(timeoutSec, TimeUnit.SECONDS)
        return try {
            read(call.execute(), who)
        } catch (e: IOException) {
            throw AiException("$who 沒有在 $timeoutSec 秒內回覆（或連線斷了）")
        }
    }

    private fun read(response: Response, who: String): String {
        response.use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.isSuccessful) return body
            val detail = try {
                val o = JSONObject(body)
                o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: o.optString("detail").takeIf { it.isNotBlank() }
                    ?: body
            } catch (e: JSONException) {
                body
            }
            val hint = when (resp.code) {
                400, 401, 403 -> "（金鑰或型號可能不對）"
                404, 410 -> "（這個型號不存在或已下架，到設定按「測試金鑰」換一個）"
                429 -> "（用太快或額度用完了）"
                else -> ""
            }
            throw AiException("$who 回報錯誤 ${resp.code}$hint：${detail.take(200)}", resp.code)
        }
    }
}

/** Retries rate-limit and overload errors a few times; other errors go straight up. */
suspend fun <T> retrying(times: Int = 3, waitMs: Long = 20_000, block: () -> T): T {
    var attempt = 0
    while (true) {
        try {
            return block()
        } catch (e: AiException) {
            attempt++
            if (attempt >= times || e.httpCode !in setOf(429, 500, 503)) throw e
            delay(waitMs * attempt)
        }
    }
}

/** "MM:SS", "H:MM:SS" or "MM:SS.s" → milliseconds, -1 if unreadable. Minutes may exceed 59. */
fun parseTimestampMs(s: String): Long {
    val parts = s.trim().split(":")
    if (parts.size !in 2..3) return -1
    val seconds = parts.last().toDoubleOrNull() ?: return -1
    val whole = parts.dropLast(1).map { it.toLongOrNull() ?: return -1 }
    val minutes = whole.fold(0L) { acc, v -> acc * 60 + v }
    return minutes * 60_000 + (seconds * 1000).toLong()
}

/** Parses `[{"s":..,"t":..}]`; a reply cut off mid-way keeps every complete entry. */
fun parseLenientArray(text: String): List<Pair<String, String>> {
    val clean = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    val arr = try {
        JSONArray(clean)
    } catch (e: JSONException) {
        val end = clean.lastIndexOf('}')
        if (end < 0) return emptyList()
        try {
            JSONArray(clean.substring(0, end + 1) + "]")
        } catch (e2: JSONException) {
            return emptyList()
        }
    }
    return arr.mapObjects { it.optString("s") to it.optString("t") }
}

/**
 * Extracts sentence translation objects from an AI reply, rescuing every complete `{...}` item inside `"items"`
 * (or a bare JSON array) even if a very long whole-episode response was cut off mid-way.
 */
fun parseTranslationItems(raw: String): List<JSONObject> {
    val clean = raw
        .replace(Regex("(?s)<think>.*?</think>"), "")
        .replace("<think>", "")
        .replace(Regex("```(?:json)?"), "")
        .trim()
    if (clean.isEmpty()) return emptyList()

    runCatching { JsonRescue.extract(raw) }.getOrNull()?.optJSONArray("items")?.let { arr ->
        return arr.mapObjects { it }
    }
    if (clean.startsWith("[")) {
        runCatching { JSONArray(clean) }.getOrNull()?.let { arr ->
            return arr.mapObjects { it }
        }
    }

    val itemsKey = Regex("\"items\"\\s*:\\s*\\[").find(clean)
    val arrayStart = itemsKey?.range?.last ?: clean.indexOf('[').takeIf { it >= 0 } ?: return emptyList()
    val rescued = mutableListOf<JSONObject>()
    var depth = 0
    var objStart = -1
    var inString = false
    var escaped = false
    for (i in (arrayStart + 1) until clean.length) {
        val ch = clean[i]
        if (inString) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{' -> {
                if (depth == 0) objStart = i
                depth++
            }
            '}' -> if (depth > 0) {
                depth--
                if (depth == 0 && objStart >= 0) {
                    val slice = clean.substring(objStart, i + 1)
                    val parsed = runCatching { JSONObject(slice) }.getOrNull()
                        ?: runCatching { JSONObject(slice.replace(Regex(",\\s*([}\\]])"), "$1")) }.getOrNull()
                    if (parsed != null && parsed.has("i")) rescued += parsed
                    objStart = -1
                }
            }
            ']' -> if (depth == 0) break
        }
    }
    return rescued
}

private fun extractJsonObject(text: String): JSONObject {
    val start = text.indexOf('{')
    val end = text.lastIndexOf('}')
    if (start < 0 || end <= start) throw AiException("AI 回的內容看不懂")
    return try {
        JSONObject(text.substring(start, end + 1))
    } catch (e: JSONException) {
        throw AiException("AI 回的內容看不懂")
    }
}

object Gemini {
    private const val BASE = "https://generativelanguage.googleapis.com"
    private const val WHO = "Gemini"

    /** Gemini 4 / Helium models ignore custom sampling params; omit temperature per Google's migration guide. */
    private fun isGemini4(model: String): Boolean =
        model == "gemini-helium" || model.startsWith("gemini-4-")

    fun listModels(key: String): List<String> {
        val req = Request.Builder().url("$BASE/v1beta/models?pageSize=200").header("x-goog-api-key", key).build()
        val models = JSONObject(Http.execute(req, WHO)).optJSONArray("models") ?: JSONArray()
        return models.mapObjects { it }
            .filter { it.optJSONArray("supportedGenerationMethods")?.toString()?.contains("generateContent") == true }
            .map { it.optString("name").removePrefix("models/") }
    }

    /** Uploads the audio with the Files API and returns its file URI once it is ready. */
    fun upload(key: String, file: File, mime: String): String {
        val start = Request.Builder().url("$BASE/upload/v1beta/files")
            .header("x-goog-api-key", key)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Header-Content-Length", file.length().toString())
            .header("X-Goog-Upload-Header-Content-Type", mime)
            .post(JSONObject().put("file", JSONObject().put("display_name", file.name)).toString().toRequestBody(Http.JSON))
            .build()
        val uploadUrl = Http.client.newCall(start).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw AiException("Gemini 不讓上傳（${resp.code}）：${resp.body?.string().orEmpty().take(200)}", resp.code)
            }
            resp.header("x-goog-upload-url") ?: throw AiException("Gemini 沒給上傳位置")
        }

        val send = Request.Builder().url(uploadUrl)
            .header("X-Goog-Upload-Offset", "0")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .post(file.asRequestBody(mime.toMediaType()))
            .build()
        var info = JSONObject(Http.execute(send, WHO)).getJSONObject("file")

        var waited = 0
        while (info.optString("state") == "PROCESSING" && waited < 60) {
            Thread.sleep(2000)
            waited++
            val poll = Request.Builder().url("$BASE/v1beta/${info.getString("name")}").header("x-goog-api-key", key).build()
            info = JSONObject(Http.execute(poll, WHO))
        }
        if (info.optString("state") == "FAILED") throw AiException("Gemini 讀不了這個聲音檔")
        return info.getString("uri")
    }

    private fun generateWithUsage(
        key: String, model: String, body: JSONObject, timeoutSec: Long = 0, failOnTruncation: Boolean = false,
    ): AiResult<String> {
        val req = Request.Builder().url("$BASE/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody(Http.JSON))
            .build()
        val resp = JSONObject(Http.execute(req, WHO, timeoutSec))
        val usage = Pricing.parseGeminiUsage(resp)
        val candidate = resp.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw AiException("Gemini 沒有回答（${resp.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()}）")
        if (failOnTruncation && candidate.optString("finishReason") == "MAX_TOKENS") {
            throw AiException("Gemini 的回覆太長，被截斷了", TRUNCATED)
        }
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val text = parts.mapObjects { it }.filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }
        return AiResult(text, usage)
    }

    /** Transcribes one time range of an uploaded audio file into timed sentences, with token usage. */
    fun transcribeRangeWithUsage(
        key: String, model: String, fileUri: String, mime: String,
        fromSec: Int, toSec: Int, context: String,
    ): AiResult<List<Sentence>> {
        fun mmss(sec: Int) = "%02d:%02d".format(sec / 60, sec % 60)
        val prompt = """
            Transcribe the spoken English in this audio word for word, but ONLY the part from ${mmss(fromSec)} to ${mmss(toSec)}.
            Rules:
            - Verbatim. Do not summarize, paraphrase, translate or skip anything that is spoken in that part.
            - One entry per sentence. Split sentences longer than about 25 words at a natural clause boundary.
            - "s" is the moment the entry starts, as MM:SS counted from the very beginning of the whole audio file.
            - "t" is the text of the entry.
            - Leave out music, jingles and sound effects.
            Background to help you spell names correctly:
            $context
        """.trimIndent()

        val schema = JSONObject().put("type", "ARRAY").put(
            "items", JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("s", JSONObject().put("type", "STRING"))
                    .put("t", JSONObject().put("type", "STRING")))
                .put("required", JSONArray().put("s").put("t"))
        )
        val config = JSONObject()
            .put("responseMimeType", "application/json")
            .put("responseSchema", schema)
        if (!isGemini4(model)) config.put("temperature", 0)
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
                .put(JSONObject().put("fileData", JSONObject().put("mimeType", mime).put("fileUri", fileUri)))
                .put(JSONObject().put("text", prompt)))))
            .put("generationConfig", config)

        val slackMs = 5_000
        val res = generateWithUsage(key, model, body)
        val list = parseLenientArray(res.value)
            .map { (s, t) -> Sentence(parseTimestampMs(s), t.trim()) }
            .filter { it.en.isNotEmpty() && it.startMs >= 0 && it.startMs >= fromSec * 1000L - slackMs && it.startMs <= toSec * 1000L + slackMs }
            .sortedBy { it.startMs }
        return AiResult(list, res.usage)
    }

    /** Transcribes one time range of an uploaded audio file into timed sentences. */
    fun transcribeRange(
        key: String, model: String, fileUri: String, mime: String,
        fromSec: Int, toSec: Int, context: String,
    ): List<Sentence> = transcribeRangeWithUsage(key, model, fileUri, mime, fromSec, toSec, context).value

    fun chatJsonWithUsage(
        key: String, model: String, system: String, user: String, timeoutSec: Long = 0, failOnTruncation: Boolean = false,
    ): AiResult<String> {
        val config = JSONObject().put("responseMimeType", "application/json")
        if (!isGemini4(model)) config.put("temperature", 0.2)
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", user)))))
            .put("generationConfig", config)
        return generateWithUsage(key, model, body, timeoutSec, failOnTruncation)
    }

    fun chatJson(
        key: String, model: String, system: String, user: String, timeoutSec: Long = 0, failOnTruncation: Boolean = false,
    ): String = chatJsonWithUsage(key, model, system, user, timeoutSec, failOnTruncation).value
}

/** DeepSeek and NVIDIA both speak the OpenAI chat-completions format. */
object OpenAiCompat {
    fun baseUrl(p: Provider) = when (p) {
        Provider.NVIDIA -> "https://integrate.api.nvidia.com/v1"
        Provider.DEEPSEEK -> "https://api.deepseek.com"
        Provider.GEMINI -> error("Gemini has its own API")
    }

    fun listModels(p: Provider, key: String): List<String> {
        val req = Request.Builder().url("${baseUrl(p)}/models").header("Authorization", "Bearer $key").build()
        val data = JSONObject(Http.execute(req, p.label)).optJSONArray("data") ?: JSONArray()
        return data.mapObjects { it.optString("id") }.filter { it.isNotBlank() }.sorted()
    }

    fun chatWithUsage(
        p: Provider, key: String, model: String, system: String, user: String,
        maxTokens: Int = 4096, timeoutSec: Long = 0, failOnTruncation: Boolean = false,
    ): AiResult<String> {
        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("max_tokens", maxTokens)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
        if (p == Provider.DEEPSEEK && "json" in system.lowercase()) {
            body.put("response_format", JSONObject().put("type", "json_object"))
        }
        val req = Request.Builder().url("${baseUrl(p)}/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody(Http.JSON))
            .build()
        val resp = JSONObject(Http.execute(req, p.label, timeoutSec))
        val usage = Pricing.parseOpenAiUsage(resp)
        val choice = resp.optJSONArray("choices")?.optJSONObject(0) ?: throw AiException("${p.label} 沒有回答")
        // Reasoning models spend max_tokens on thinking first; a cut-off reply is never valid JSON, so say so.
        if (failOnTruncation && choice.optString("finish_reason") == "length") {
            throw AiException("${p.label} 的回覆太長，在 $maxTokens tokens 被截斷了", TRUNCATED)
        }
        val message = choice.optJSONObject("message") ?: throw AiException("${p.label} 沒有回答")
        // A JSON null reads back as the text "null" with optString.
        val text = if (message.isNull("content")) "" else message.optString("content")
        return AiResult(text, usage)
    }

    fun chat(
        p: Provider, key: String, model: String, system: String, user: String,
        maxTokens: Int = 4096, timeoutSec: Long = 0, failOnTruncation: Boolean = false,
    ): String = chatWithUsage(p, key, model, system, user, maxTokens, timeoutSec, failOnTruncation).value
}

object Ai {
    fun listModels(p: Provider, key: String): List<String> =
        if (p == Provider.GEMINI) Gemini.listModels(key) else OpenAiCompat.listModels(p, key)

    /**
     * Checks the key and returns the models it can use. NVIDIA's model list is public, so there the key
     * (and the model) are proven with a one-word chat instead.
     */
    fun verify(p: Provider, key: String, model: String): List<String> {
        val models = listModels(p, key)
        if (p == Provider.NVIDIA) OpenAiCompat.chat(p, key, suggestModel(p, models, model), "Reply with OK.", "hi", maxTokens = 8)
        return models
    }

    /** Sends a one-word chat to [model]; null when it answers, otherwise the short reason it did not. */
    fun probe(p: Provider, key: String, model: String): String? = try {
        if (p == Provider.GEMINI) Gemini.chatJson(key, model, "Reply with the JSON {\"ok\":true}.", "hi", 30)
        else OpenAiCompat.chat(p, key, model, "Reply with OK.", "hi", maxTokens = 8, timeoutSec = 30)
        null
    } catch (e: Exception) {
        e.message ?: "沒有回應"
    }

    /** Keeps [current] if the provider still offers it; providers retire models often, so otherwise pick a likely one. */
    fun suggestModel(p: Provider, models: List<String>, current: String): String {
        if (current in models || models.isEmpty()) return current
        val pick = when (p) {
            Provider.GEMINI -> {
                val unwanted = listOf("lite", "image", "tts", "live", "audio", "embedding", "robotics", "computer", "transcribe", "decision")
                listOf(
                    "gemini-helium",
                    "gemini-4-neon",
                    "gemini-4-carbon",
                    "gemini-4-hydrogen",
                    "gemini-3.8-flash",
                    "gemini-3.6-flash",
                    "gemini-3.5-flash",
                    "gemini-flash-latest",
                ).firstOrNull { it in models }
                    ?: models.filter {
                        ("helium" in it || "neon" in it || "carbon" in it || "pro" in it || "flash" in it) &&
                            unwanted.none { u -> u in it }
                    }.maxOrNull()
            }
            Provider.NVIDIA -> models.filter { it.startsWith("deepseek-ai/deepseek-v") }.maxOrNull()
                ?: models.firstOrNull { it.startsWith("z-ai/glm-") }
            Provider.DEEPSEEK -> models.firstOrNull { it == "deepseek-flash" }
                ?: models.firstOrNull { "flash" in it } ?: models.first()
        }
        return pick ?: current
    }

    /** Shared by translation and the catch-up pass, so both mark the same kind of words. */
    private const val VERB_RULE = "主要子句和所有子句裡的動詞都要，包含 be 動詞、助動詞與否定（例如 is、should be revived、don't see、align），" +
        "依原文順序，每個都必須和原文拼法完全相同；不含 to、名詞或形容詞。"

    private const val VERBS_SYSTEM = """我會給你一個 JSON，裡面是 BBC 節目的英文句子。請列出每一句的動詞。
規則：$VERB_RULE
只輸出 JSON，格式：{"items":[{"i":0,"v":["動詞"]}]}
i 要跟輸入的一樣，每一句都要有，不可以漏；沒有動詞就給空陣列。"""

    private const val TRANSLATE_SYSTEM = """你是幫台灣學生練英文聽力的老師。我會給你一個 JSON，裡面是 BBC 節目的英文逐字稿（通常是整集完整內容）。
請先通讀全文，掌握節目主題、上下文脈絡、人名與專有名詞，再把每一句翻成自然、通順、前後文連貫的繁體中文（台灣用語）；同一人名與專有名詞在全文中譯法要保持一致。
同時為每一句挑出 0 到 3 個對中級學習者比較難的單字或片語，附上簡短的繁體中文意思。
v 列出這句英文裡的動詞：$VERB_RULE
只輸出 JSON，格式：{"items":[{"i":0,"zh":"中文翻譯","words":[{"en":"單字","zh":"意思"}],"v":["動詞"]}]}
i 要跟輸入的一樣，每一句都要有，不可以漏。"""

    private const val TOPICS_SYSTEM = """你是幫台灣學生練英文聽力的老師。我會給你一集 BBC 節目的逐字稿，每行開頭是句子編號。
請依內容把節目分成 1～8 個主題：新聞節目通常一則新聞一個主題；整集只談一件事就只給一個主題。開場、片頭、廣告不要自成主題。
每個主題給：
- start：這個主題第一句的編號
- title：簡短英文標題（不超過 8 個字）；titleZh：繁體中文標題
- points：3～5 個重點。en 是一句簡單的英文（中級學習者看得懂，盡量用節目裡的關鍵字），zh 是它的繁體中文（台灣用語）
不得加入節目沒說的事實。
只輸出 JSON，格式：{"topics":[{"start":0,"title":"英文標題","titleZh":"中文標題","points":[{"en":"English point","zh":"中文重點"}]}]}"""

    /** One small catch-up translation call may take this long before it counts as stuck. */
    const val TRANSLATE_TIMEOUT_SEC = 90L
    /** Whole-episode translation processes an entire transcript at once, so give it generous time. */
    const val WHOLE_TRANSLATE_TIMEOUT_SEC = 300L

    /**
     * Returns the sentences of [batch] with Chinese and vocabulary filled in together with API token usage.
     * When [wholeEpisode] is true (or [batch] is large), uses the longer timeout and rescues any complete items
     * even if an unusually long output is cut off mid-JSON.
     */
    fun translateWithUsage(
        s: Settings,
        p: Provider,
        batch: List<IndexedValue<Sentence>>,
        wholeEpisode: Boolean = false,
    ): AiResult<Map<Int, Sentence>> {
        val large = wholeEpisode || batch.size > 20
        val timeoutSec = if (large) WHOLE_TRANSLATE_TIMEOUT_SEC else TRANSLATE_TIMEOUT_SEC
        val maxTokens = if (large) 8192 else 4096
        val user = JSONObject().put("sentences", batch.toJsonArray { JSONObject().put("i", it.index).put("en", it.value.en) }).toString()
        val res = if (p == Provider.GEMINI) Gemini.chatJsonWithUsage(s.key(p), s.model(p), TRANSLATE_SYSTEM, user, timeoutSec)
        else OpenAiCompat.chatWithUsage(p, s.key(p), s.model(p), TRANSLATE_SYSTEM, user, maxTokens = maxTokens, timeoutSec = timeoutSec)
        val raw = res.value
        // Reasoning models may put their thinking, braces and all, in front of the answer.
        val reply = raw.replace(Regex("(?s)<think>.*?</think>"), "").trim()

        val items = parseTranslationItems(raw)
        if (items.isEmpty()) {
            val validEmpty = runCatching { JsonRescue.extract(raw).optJSONArray("items") != null }.getOrDefault(false)
            if (!validEmpty) {
                val shown = reply.replace(Regex("\\s+"), " ").take(60)
                throw AiException(if (shown.isEmpty()) "${p.label} 回了空白" else "${p.label} 的回答讀不懂：$shown…")
            }
        }
        val byIndex = batch.associate { it.index to it.value }
        val map = items.mapNotNull { o ->
            val original = byIndex[o.optInt("i", -1)] ?: return@mapNotNull null
            val words = (o.optJSONArray("words") ?: JSONArray()).mapObjects { Word(it.optString("en"), it.optString("zh")) }
                .filter { it.en.isNotBlank() }
            o.optInt("i") to original.copy(zh = o.optString("zh"), words = words, verbs = verbsOf(o, original.en))
        }.toMap()
        return AiResult(map, res.usage)
    }

    /** Returns the sentences of [batch] with Chinese and vocabulary filled in; index = position in the transcript. */
    fun translate(
        s: Settings,
        p: Provider,
        batch: List<IndexedValue<Sentence>>,
        wholeEpisode: Boolean = false,
    ): Map<Int, Sentence> = translateWithUsage(s, p, batch, wholeEpisode).value

    /** Keeps only verbs that really are in the sentence; null when the reply had no "v" at all. */
    private fun verbsOf(o: JSONObject, english: String): List<String>? {
        val arr = o.optJSONArray("v") ?: return null
        return (0 until arr.length()).map { arr.optString(it).trim() }
            .filter { it.isNotEmpty() && english.contains(it, ignoreCase = true) }
    }

    /** Splits the whole episode into topics with English key points and their Chinese. One call per episode. */
    fun topics(s: Settings, p: Provider, sentences: List<Sentence>): List<Topic> {
        val user = sentences.withIndex().joinToString("\n") { "${it.index}: ${it.value.en}" }
        val raw = if (p == Provider.GEMINI) Gemini.chatJson(s.key(p), s.model(p), TOPICS_SYSTEM, user, 240, failOnTruncation = true)
        else OpenAiCompat.chat(p, s.key(p), s.model(p), TOPICS_SYSTEM, user, maxTokens = 8192, timeoutSec = 240, failOnTruncation = true)
        val obj = try {
            JsonRescue.extract(raw)
        } catch (e: IllegalArgumentException) {
            throw AiException("${p.label} 整理主題失敗：${e.message}")
        }
        val topics = topicsFromJson(obj.optJSONArray("topics") ?: JSONArray(), sentences.size)
        if (topics.isEmpty()) throw AiException("${p.label} 沒有整理出主題")
        return topics
    }

    /** Finds the verbs of sentences translated before verbs were tagged. Returns index → verbs. */
    fun tagVerbs(s: Settings, p: Provider, batch: List<IndexedValue<Sentence>>): Map<Int, List<String>> {
        val user = JSONObject().put("sentences", batch.toJsonArray { JSONObject().put("i", it.index).put("en", it.value.en) }).toString()
        val raw = if (p == Provider.GEMINI) Gemini.chatJson(s.key(p), s.model(p), VERBS_SYSTEM, user, TRANSLATE_TIMEOUT_SEC)
        else OpenAiCompat.chat(p, s.key(p), s.model(p), VERBS_SYSTEM, user, timeoutSec = TRANSLATE_TIMEOUT_SEC)
        val reply = raw.replace(Regex("(?s)<think>.*?</think>"), "").trim()
        val items = extractJsonObject(reply).optJSONArray("items") ?: JSONArray()
        val byIndex = batch.associate { it.index to it.value }
        return items.mapObjects { it }.mapNotNull { o ->
            val original = byIndex[o.optInt("i", -1)] ?: return@mapNotNull null
            verbsOf(o, original.en)?.let { o.optInt("i") to it }
        }.toMap()
    }
}
