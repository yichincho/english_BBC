package com.yichincho.englishbbc.data

import android.content.Context
import ai.models.Catalog
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

data class FeedState(val loading: Boolean = false, val episodes: List<Episode> = emptyList(), val error: String = "")

/** App-wide state and the download → transcript → translation pipeline. */
object Repo {
    private const val CHUNK_SEC = 600
    /** Whole-episode translation runs first in one call; these batch sizes only catch up skipped or truncated lines. */
    private val FALLBACK_BATCH_SIZES = listOf(40, 15)

    /** After this many batches in a row bring back no Chinese, translating stops and says why. */
    private const val MAX_FAILED_BATCHES = 3

    private lateinit var filesDir: File
    private lateinit var settingsStore: SettingsStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val settings = MutableStateFlow(Settings())
    val library = MutableStateFlow<List<LibraryItem>>(emptyList())
    val saved = MutableStateFlow<List<SavedSentence>>(emptyList())
    val transcripts = MutableStateFlow<Map<String, List<Sentence>>>(emptyMap())
    val feeds = MutableStateFlow<Map<String, FeedState>>(emptyMap())
    /** Episode id → its topic highlights, once made. */
    val topics = MutableStateFlow<Map<String, List<Topic>>>(emptyMap())
    /** Episode id → why the highlights could not be made, so the card can say so and offer a retry. */
    val topicErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    const val TOPICS_STAGE = "整理主題重點"

    /** The shared model list from yichincho/ai-models; null until the bundled copy has been read. */
    val catalog = MutableStateFlow<Catalog?>(null)

    /** Episode id → what is being done to it right now. */
    val working = MutableStateFlow<Map<String, String>>(emptyMap())
    private val jobs = ConcurrentHashMap<String, Job>()

    fun init(context: Context) {
        filesDir = context.filesDir
        File(filesDir, "audio").mkdirs()
        File(filesDir, "transcripts").mkdirs()
        settingsStore = SettingsStore(context)
        settings.value = settingsStore.load()
        library.value = readArray("library.json").mapObjects(::libraryItemFromJson).map {
            val item = it.copy(hasAudio = audioFile(it.episode.id).exists(), hasTranscript = transcriptComplete(it.episode.id))
            // Libraries saved before the counts existed get them once from the transcript itself.
            if (item.hasTranscript && item.sentenceCount == 0) item.withCounts(readTranscript(item.episode.id)) else item
        }
        saved.value = readArray("saved.json").mapObjects(::savedSentenceFromJson)
        val bundled = context.assets.open("models.json").bufferedReader().use { it.readText() }
        catalog.value = runCatching { Catalog.parse(bundled) }.getOrNull()
        // The online list is newer than the copy in the APK; it replaces it as soon as it arrives.
        scope.launch { catalog.value = Catalog.load(File(filesDir, "models.json"), bundled) }
    }

    /** Models to offer for [p]: keeps newer built-in Gemini flagship presets alongside the shared list. */
    fun presetModels(p: Provider): List<String> {
        val spec = catalog.value?.get(p.name) ?: return PRESET_MODELS[p].orEmpty()
        val failed = spec.models.filter { it.status == "fail" }.map { it.id }.toSet()
        val fromCatalog = spec.choices()
        val extras = if (p == Provider.GEMINI) {
            PRESET_MODELS[p].orEmpty().filter { it !in failed && it !in fromCatalog }
        } else {
            emptyList()
        }
        return (extras + fromCatalog).ifEmpty { PRESET_MODELS[p].orEmpty() }
    }

    fun audioFile(id: String) = File(filesDir, "audio/$id.mp3")
    private fun transcriptFile(id: String) = File(filesDir, "transcripts/$id.json")

    /** Exists only while a transcript is unfinished; holds how many seconds of audio are already written down. */
    private fun progressFile(id: String) = File(filesDir, "transcripts/$id.progress")
    private fun topicsFile(id: String) = File(filesDir, "transcripts/$id.topics.json")

    private fun transcriptComplete(id: String) = transcriptFile(id).exists() && !progressFile(id).exists()

    private fun readArray(name: String): JSONArray {
        val f = File(filesDir, name)
        return try {
            if (f.exists()) JSONArray(f.readText()) else JSONArray()
        } catch (e: Exception) {
            JSONArray()
        }
    }

    /** [text] is read inside the lock so a slower, older write can never land on top of a newer one. */
    @Synchronized
    private fun writeAtomically(target: File, text: () -> String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text())
        tmp.renameTo(target)
    }

    private fun persistLibrary() = scope.launch {
        writeAtomically(File(filesDir, "library.json")) { library.value.toJsonArray { it.toJson() }.toString() }
    }

    private fun persistSaved() = scope.launch {
        writeAtomically(File(filesDir, "saved.json")) { saved.value.toJsonArray { it.toJson() }.toString() }
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        settings.update(transform)
        settingsStore.save(settings.value)
    }

    private fun updateItem(id: String, transform: LibraryItem.() -> LibraryItem) {
        library.update { list -> list.map { if (it.episode.id == id) it.transform() else it } }
        persistLibrary()
    }

    private fun setStage(id: String, stage: String) = working.update { it + (id to stage) }

    // ---- feeds ----

    fun loadFeed(url: String, force: Boolean = false) {
        val current = feeds.value[url]
        if (current != null && (current.loading || (!force && current.episodes.isNotEmpty()))) return
        feeds.update { it + (url to FeedState(loading = true, episodes = current?.episodes.orEmpty())) }
        scope.launch {
            val state = try {
                FeedState(episodes = Rss.fetch(url).second)
            } catch (e: Exception) {
                FeedState(episodes = current?.episodes.orEmpty(), error = e.message ?: "讀不到節目清單")
            }
            feeds.update { it + (url to state) }
        }
    }

    /** Checks that [url] is a podcast feed and adds it to the list. Returns an error message or null. */
    suspend fun addCustomFeed(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val (title, episodes) = Rss.fetch(url)
            if (episodes.isEmpty()) return@withContext "這個網址裡沒有可以聽的節目"
            updateSettings { s ->
                if (s.allFeeds().any { it.url == url }) s.copy(enabledFeeds = s.enabledFeeds + url)
                else s.copy(customFeeds = s.customFeeds + Feed(title.ifBlank { url }, url), enabledFeeds = s.enabledFeeds + url)
            }
            feeds.update { it + (url to FeedState(episodes = episodes)) }
            null
        } catch (e: Exception) {
            e.message ?: "讀不到這個網址"
        }
    }

    // ---- library ----

    fun add(episode: Episode) {
        if (library.value.any { it.episode.id == episode.id }) return
        library.update { listOf(LibraryItem(episode, System.currentTimeMillis())) + it }
        persistLibrary()
        prepare(episode.id)
    }

    fun remove(id: String) {
        library.update { list -> list.filterNot { it.episode.id == id } }
        transcripts.update { it - id }
        topics.update { it - id }
        persistLibrary()
        scope.launch {
            audioFile(id).delete()
            transcriptFile(id).delete()
            progressFile(id).delete()
            topicsFile(id).delete()
        }
    }

    fun savePosition(id: String, positionMs: Long) = updateItem(id) { copy(lastPositionMs = positionMs) }

    fun recordListened(id: String) = updateItem(id) { copy(listenCount = listenCount + 1, lastPositionMs = 0) }

    fun toggleSaved(episode: Episode, sentence: Sentence) {
        val exists = saved.value.any { it.episodeId == episode.id && it.startMs == sentence.startMs }
        saved.update { list ->
            if (exists) list.filterNot { it.episodeId == episode.id && it.startMs == sentence.startMs }
            else listOf(SavedSentence(episode.id, episode.title, sentence.startMs, sentence.en, sentence.zh)) + list
        }
        persistSaved()
    }

    fun removeSaved(s: SavedSentence) {
        saved.update { it - s }
        persistSaved()
    }

    // ---- transcripts ----

    fun loadTranscript(id: String) {
        if (transcripts.value.containsKey(id)) return
        scope.launch {
            val f = transcriptFile(id)
            if (!f.exists()) return@launch
            val list = try {
                JSONArray(f.readText()).mapObjects(::sentenceFromJson)
            } catch (e: Exception) {
                return@launch
            }
            transcripts.update { if (it.containsKey(id)) it else it + (id to list) }
            val saved = runCatching { topicsFromJson(JSONArray(topicsFile(id).readText()), list.size) }.getOrNull()
            if (!saved.isNullOrEmpty()) topics.update { it + (id to saved) }
        }
    }

    private fun readTranscript(id: String): List<Sentence> = try {
        JSONArray(transcriptFile(id).readText()).mapObjects(::sentenceFromJson)
    } catch (e: Exception) {
        emptyList()
    }

    private fun LibraryItem.withCounts(list: List<Sentence>) =
        copy(sentenceCount = list.size, translatedCount = list.count { it.zh.isNotBlank() })

    private fun saveTranscript(id: String, list: List<Sentence>) {
        writeAtomically(transcriptFile(id)) { list.toJsonArray { it.toJson() }.toString() }
        transcripts.update { it + (id to list) }
        updateItem(id) { withCounts(list) }
    }

    // ---- pipeline ----

    /** Does whatever is still missing for this episode: audio, transcript, translation. */
    fun prepare(id: String) {
        if (working.value.containsKey(id)) return
        val episode = library.value.firstOrNull { it.episode.id == id }?.episode ?: return
        setStage(id, "排隊中")
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                updateItem(id) { copy(error = "") }
                if (!audioFile(id).exists()) download(episode)
                updateItem(id) { copy(hasAudio = true) }

                val s = settings.value
                if (!transcriptComplete(id)) {
                    if (s.geminiKey.isBlank()) throw AiException("還沒設定 Gemini 金鑰，所以只有聲音、沒有原稿")
                    transcribe(episode, s)
                }
                updateItem(id) { copy(hasTranscript = true) }
                translateMissing(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateItem(id) { copy(error = e.message ?: e.javaClass.simpleName) }
            } finally {
                // A stopped job may finish after a new one has started; only the current job clears the stage.
                if (jobs.remove(id, coroutineContext.job)) working.update { it - id }
            }
        }
        jobs[id] = job
        job.start()
    }

    /** Episodes whose background extras already ran (or gave up) since the app started; tried once per launch. */
    private val enrichTried = ConcurrentHashMap.newKeySet<String>()

    /**
     * Fills in what older episodes lack, once, in the background: the topic highlights first (the reader sees
     * them first), then the verbs of sentences translated before verbs were tagged. Both are saved, so they are
     * never paid for twice; failures end quietly and the topic card shows what went wrong.
     */
    fun enrichIfNeeded(id: String) {
        val start = transcripts.value[id] ?: return
        // A transcript that reached memory by being saved, not loaded, has not had its highlights read yet.
        if (!topics.value.containsKey(id) && topicsFile(id).exists()) {
            val saved = runCatching { topicsFromJson(JSONArray(topicsFile(id).readText()), start.size) }.getOrNull()
            if (!saved.isNullOrEmpty()) topics.update { it + (id to saved) }
        }
        if (working.value.containsKey(id) || settings.value.translatorProvider() == null) return
        if (start.isEmpty() || !transcriptComplete(id)) return
        val needTopics = !topicsFile(id).exists()
        val needVerbs = start.any { it.verbs == null && it.zh.isNotBlank() }
        if (!(needTopics || needVerbs) || !enrichTried.add(id)) return
        setStage(id, if (needTopics) TOPICS_STAGE else "標記動詞")
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (needTopics) makeTopics(id, start)
                if (needVerbs) tagVerbs(id, start)
            } finally {
                if (jobs.remove(id, coroutineContext.job)) working.update { it - id }
            }
        }
        jobs[id] = job
        job.start()
    }

    /** Throws the saved highlights away and asks the AI again. */
    fun remakeTopics(id: String) {
        if (working.value.containsKey(id)) return
        topicsFile(id).delete()
        topics.update { it - id }
        topicErrors.update { it - id }
        enrichTried.remove(id)
        enrichIfNeeded(id)
    }

    private suspend fun makeTopics(id: String, sentences: List<Sentence>) {
        val s = settings.value
        val provider = s.translatorProvider() ?: return
        setStage(id, TOPICS_STAGE)
        topicErrors.update { it - id }
        try {
            val list = retrying { Ai.topics(s, provider, sentences) }
            currentCoroutineContext().ensureActive()
            writeAtomically(topicsFile(id)) { list.toJsonArray { it.toJson() }.toString() }
            topics.update { it + (id to list) }
        } catch (e: AiException) {
            topicErrors.update { it + (id to (e.message ?: "整理主題失敗")) }
        }
    }

    private suspend fun tagVerbs(id: String, start: List<Sentence>) {
        var failed = 0
        val todo = start.withIndex().filter { it.value.verbs == null && it.value.zh.isNotBlank() }
        for ((n, batch) in todo.chunked(20).withIndex()) {
            val s = settings.value
            val provider = s.translatorProvider() ?: return
            setStage(id, "標記動詞 ${n * 20}/${todo.size} 句")
            val tagged = try {
                retrying { Ai.tagVerbs(s, provider, batch) }
            } catch (e: AiException) {
                emptyMap()
            }
            currentCoroutineContext().ensureActive()
            if (tagged.isEmpty()) {
                if (++failed >= MAX_FAILED_BATCHES) return
                continue
            }
            failed = 0
            // Re-read so a translation saved meanwhile is not overwritten.
            val latest = transcripts.value[id] ?: return
            saveTranscript(id, latest.mapIndexed { i, sentence ->
                tagged[i]?.takeIf { sentence.en == start.getOrNull(i)?.en }?.let { sentence.copy(verbs = it) } ?: sentence
            })
        }
    }

    /** Stops translating [id]. A call already sent to the AI ends on its own; its answer is thrown away. */
    fun stop(id: String) {
        jobs.remove(id)?.cancel() ?: return
        working.update { it - id }
        updateItem(id) { copy(error = "已停止翻譯（$translatedCount/$sentenceCount 句）") }
    }

    private fun download(episode: Episode) {
        val id = episode.id
        setStage(id, "下載聲音")
        val target = audioFile(id)
        val tmp = File(target.parentFile, target.name + ".part")
        Http.client.newCall(Request.Builder().url(episode.audioUrl).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw AiException("聲音下載失敗（HTTP ${resp.code}）")
            val body = resp.body ?: throw AiException("聲音下載失敗")
            val total = body.contentLength()
            var done = 0L
            var lastShown = -1L
            body.byteStream().use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        val percent = if (total > 0) done * 100 / total else -1
                        if (percent != lastShown && percent >= 0) {
                            lastShown = percent
                            setStage(id, "下載聲音 $percent%")
                        }
                    }
                }
            }
        }
        if (!tmp.renameTo(target)) throw AiException("聲音存檔失敗")
    }

    private fun durationSecOf(file: File): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            ((r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000).toInt()
        } catch (e: Exception) {
            0
        } finally {
            r.release()
        }
    }

    private suspend fun transcribe(episode: Episode, s: Settings) {
        val id = episode.id
        val file = audioFile(id)
        val mime = if (episode.audioUrl.substringBefore('?').endsWith(".m4a")) "audio/aac" else "audio/mp3"

        setStage(id, "把聲音交給 Gemini")
        val uri = retrying { Gemini.upload(s.geminiKey, file, mime) }

        val total = durationSecOf(file).takeIf { it > 0 } ?: episode.durationSec.takeIf { it > 0 }
            ?: throw AiException("不知道這集有多長，沒辦法寫原稿")
        val context = "Programme: ${episode.feedTitle}\nEpisode: ${episode.title}\n${episode.description.take(1500)}"

        // Each finished chunk is saved straight away, so a failure or a closed app resumes here instead of starting over.
        val all = ArrayList<Sentence>()
        var from = 0
        val resumeAt = progressFile(id).takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: 0
        if (resumeAt > 0 && transcriptFile(id).exists()) {
            all += JSONArray(transcriptFile(id).readText()).mapObjects(::sentenceFromJson)
            from = resumeAt
        } else {
            updateItem(id) { copy(transcribeCostUsd = 0.0) }
        }
        // The marker goes down before any transcript text, so a partly written transcript is never taken for a whole one.
        progressFile(id).writeText(from.toString())
        while (from < total) {
            val to = min(from + CHUNK_SEC, total)
            setStage(id, "寫原稿 ${from * 100 / total}%")
            val partRes = retrying { Gemini.transcribeRangeWithUsage(s.geminiKey, s.geminiModel, uri, mime, from, to, context) }
            val chunkCost = Pricing.costUsd(Provider.GEMINI, s.geminiModel, partRes.usage)
            if (chunkCost > 0.0) updateItem(id) { copy(transcribeCostUsd = transcribeCostUsd + chunkCost) }
            val part = partRes.value
            val lastStart = all.lastOrNull()?.startMs ?: -1
            // Timestamps are whole seconds, so short sentences can share one; nudge them apart to keep the order strict.
            for (sentence in part.filter { it.startMs > lastStart }) {
                val previous = all.lastOrNull()?.startMs ?: -1
                all += if (sentence.startMs > previous) sentence else sentence.copy(startMs = previous + 400)
            }
            from = to
            saveTranscript(id, all.toList())
            progressFile(id).writeText(to.toString())
        }
        if (all.isEmpty()) {
            transcriptFile(id).delete()
            progressFile(id).delete()
            throw AiException("Gemini 沒有寫出原稿，可以再試一次或換型號")
        }
        progressFile(id).delete()
    }

    /**
     * Translates the whole episode in one request first so the model has full context across every story and speaker.
     * If any sentences are skipped or a model with a smaller output cap cuts off mid-way, only the remaining blank
     * sentences are sent in follow-up catch-up batches. Settings are re-read before each call so model switches take effect.
     */
    private suspend fun translateMissing(id: String) {
        if (settings.value.translatorProvider() == null) return
        var list = transcripts.value[id] ?: readTranscript(id)
        updateItem(id) { withCounts(list) }
        var failedInARow = 0
        var lastProblem = ""

        suspend fun runBatch(
            batch: List<IndexedValue<Sentence>>,
            wholeEpisode: Boolean,
            stageTitle: (Settings, Provider, Int, Long) -> String,
        ): Boolean {
            val s = settings.value
            val provider = s.translatorProvider() ?: return false
            val model = s.model(provider)
            val done = list.count { it.zh.isNotBlank() }
            var problem = ""
            val translatedRes = coroutineScope {
                val started = System.currentTimeMillis()
                val ticker = launch {
                    while (true) {
                        val waited = (System.currentTimeMillis() - started) / 1000
                        val prev = if (lastProblem.isEmpty()) "" else "\n前一次：$lastProblem"
                        setStage(id, stageTitle(s, provider, done, waited) + prev)
                        delay(1000)
                    }
                }
                try {
                    retrying { Ai.translateWithUsage(s, provider, batch, wholeEpisode = wholeEpisode) }
                } catch (e: AiException) {
                    // A bad key or an empty quota will not fix itself; anything else can fall back to catch-up batches.
                    if (e.httpCode in setOf(400, 401, 403, 404, 410)) throw AiException("原稿好了，但翻譯失敗：${e.message}")
                    problem = e.message.orEmpty()
                    AiResult(emptyMap<Int, Sentence>(), TokenUsage())
                } finally {
                    ticker.cancel()
                }
            }
            currentCoroutineContext().ensureActive()
            val callCost = Pricing.costUsd(provider, model, translatedRes.usage)
            if (callCost > 0.0) updateItem(id) { copy(translateCostUsd = translateCostUsd + callCost) }
            val useful = translatedRes.value.filterValues { it.zh.isNotBlank() }
            if (useful.isEmpty()) {
                lastProblem = problem.ifEmpty { "${provider.label} 回了，但沒有翻到這些句子" }
                if (!wholeEpisode && ++failedInARow >= MAX_FAILED_BATCHES) {
                    throw AiException("中文翻了 $done/${list.size} 句，連續 $MAX_FAILED_BATCHES 批沒有進展。最後一次：$lastProblem。可以到設定換型號，再按「補翻譯」")
                }
                return true
            }
            failedInARow = 0
            lastProblem = ""
            list = list.mapIndexed { i, sentence -> useful[i] ?: sentence }
            saveTranscript(id, list)
            return true
        }

        // Pass 1: send every untranslated sentence together as a single whole-episode request.
        val initialMissing = list.withIndex().filter { it.value.zh.isBlank() }
        if (initialMissing.isEmpty()) return
        if (!runBatch(initialMissing, wholeEpisode = true) { s, provider, done, waited ->
                val head = if (done == 0) "翻成中文（整篇 ${initialMissing.size} 句）" else "翻成中文（補翻 ${initialMissing.size} 句）"
                "$head\n${provider.label}（${s.model(provider)}）整篇翻譯中 $waited 秒（已完成 $done/${list.size}）"
            }
        ) return

        // Catch-up passes: only run if anything was skipped or truncated in the whole-episode pass.
        FALLBACK_BATCH_SIZES.forEachIndexed { round, batchSize ->
            val missing = list.withIndex().filter { it.value.zh.isBlank() }
            if (missing.isEmpty()) return
            for (batch in missing.chunked(batchSize)) {
                if (!runBatch(batch, wholeEpisode = false) { s, provider, done, waited ->
                        "翻成中文 $done/${list.size} 句\n補翻剩餘 ${missing.size} 句（第 ${round + 1} 輪 · ${provider.label} ${s.model(provider)}）$waited 秒"
                    }
                ) return
            }
        }
        val left = list.count { it.zh.isBlank() }
        if (left > 0) {
            throw AiException("中文翻了 ${list.size - left}/${list.size} 句，還有 $left 句沒翻好，可以按「補翻譯」再試")
        }
    }

    suspend fun testProvider(p: Provider, key: String, model: String): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            Result.success(Ai.verify(p, key, model))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Probes every model in [models] one by one; [onEach] gets null for a model that answered. */
    suspend fun probeModels(p: Provider, key: String, models: List<String>, onEach: (String, String?) -> Unit) =
        withContext(Dispatchers.IO) {
            models.forEach { m ->
                val reason = Ai.probe(p, key, m)
                withContext(Dispatchers.Main) { onEach(m, reason) }
            }
        }
}
