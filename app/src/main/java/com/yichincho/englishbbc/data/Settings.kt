package com.yichincho.englishbbc.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

val DEFAULT_FEEDS = listOf(
    Feed("Global News Podcast", "https://podcasts.files.bbci.co.uk/p02nq0gn.rss"),
    Feed("Learning English from the News", "https://podcasts.files.bbci.co.uk/p05hw4bq.rss"),
    Feed("6 Minute English", "https://podcasts.files.bbci.co.uk/p02pc9tn.rss"),
    Feed("Business Daily", "https://podcasts.files.bbci.co.uk/p002vsxs.rss"),
    Feed("World Business Report", "https://podcasts.files.bbci.co.uk/p02tb8vq.rss"),
    Feed("Six O'Clock News", "https://podcasts.files.bbci.co.uk/b006qjxt.rss"),
)

/**
 * Upper end of the volume boost slider. BBC speech is mastered 10-15 dB quieter than pop music, so in a car
 * it needs a lot; the effect's own limiter keeps peaks from clipping, at the cost of sounding flatter near the top.
 */
const val MAX_VOLUME_BOOST_DB = 30

enum class Provider(val label: String) { GEMINI("Gemini"), NVIDIA("NVIDIA"), DEEPSEEK("DeepSeek") }

/** Retired official DeepSeek aliases: migrate only known legacy values, not user-selected models. */
fun migrateLegacyDeepSeekModel(model: String): String = when (model) {
    "deepseek-chat", "deepseek-reasoner" -> "deepseek-flash"
    else -> model
}

/** Retired Gemini model IDs that should always migrate to the current default. */
fun migrateLegacyGeminiModel(model: String): String = when (model) {
    "gemini-3.7-flash", "gemini-2.5-flash", "gemini-2.5-pro" -> DEFAULT_GEMINI_MODEL
    else -> model
}

/** Older Flash defaults upgraded once so existing installs move to the stronger model automatically. */
private val AUTO_UPGRADE_GEMINI_MODELS = setOf(
    "gemini-3.8-flash",
    "gemini-3.7-flash",
    "gemini-3.6-flash",
    "gemini-3.5-flash",
    "gemini-2.5-flash",
    "gemini-2.5-pro",
    "gemini-flash-latest",
)

const val DEFAULT_GEMINI_MODEL = "gemini-helium"

/**
 * Models offered as one-tap choices before the key has been tested. NVIDIA's free endpoints change almost
 * weekly (checked 2026-10), so Settings can probe each one; the order puts the steadiest first.
 */
val PRESET_MODELS: Map<Provider, List<String>> = mapOf(
    Provider.NVIDIA to listOf(
        "z-ai/glm-5.3-flash",
        "minimaxai/minimax-m3.1-flash",
        "moonshotai/kimi-k3.1-pro",
        "nvidia/nemotron-3.5-super-vl-120b-a12b",
        "nvidia/nemotron-3-ultra-550b-a55b",
        "stepfun-ai/step-5-preview",
        "nvidia/nemotron-3.5-lightning-30b-a3b",
        "nvidia/nemotron-3.5-bolt-e4b",
    ),
    Provider.GEMINI to listOf(
        "gemini-helium",
        "gemini-4-neon",
        "gemini-4-carbon",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash-lite",
        "gemini-flash-latest",
        "gemma-4-31b-it",
    ),
)

data class Settings(
    val geminiKey: String = "",
    val geminiModel: String = DEFAULT_GEMINI_MODEL,
    val nvidiaKey: String = "",
    val nvidiaModel: String = "deepseek-ai/deepseek-v4.1-flash",
    val deepseekKey: String = "",
    val deepseekModel: String = "deepseek-flash",
    /** "auto" or a [Provider] name. */
    val translator: String = "auto",
    /** Minutes since midnight. */
    val nightStartMinute: Int = 17 * 60 + 30,
    val dayStartMinute: Int = 6 * 60,
    val cycleStartEpochDay: Long = 0,
    val fontSizeSp: Int = 16,
    val showZh: Boolean = true,
    /** Single-episode loop: when an episode ends it starts again from the top. */
    val loopEpisode: Boolean = false,
    /** Extra loudness on top of the phone's own volume, in dB; BBC audio is quiet over Bluetooth. */
    val volumeBoostDb: Int = 6,
    val enabledFeeds: Set<String> = setOf(DEFAULT_FEEDS[0].url, DEFAULT_FEEDS[1].url),
    val customFeeds: List<Feed> = emptyList(),
) {
    fun key(p: Provider) = when (p) {
        Provider.GEMINI -> geminiKey
        Provider.NVIDIA -> nvidiaKey
        Provider.DEEPSEEK -> deepseekKey
    }

    fun model(p: Provider) = when (p) {
        Provider.GEMINI -> geminiModel
        Provider.NVIDIA -> nvidiaModel
        Provider.DEEPSEEK -> deepseekModel
    }

    fun withKey(p: Provider, v: String) = when (p) {
        Provider.GEMINI -> copy(geminiKey = v)
        Provider.NVIDIA -> copy(nvidiaKey = v)
        Provider.DEEPSEEK -> copy(deepseekKey = v)
    }

    fun withModel(p: Provider, v: String) = when (p) {
        Provider.GEMINI -> copy(geminiModel = v)
        Provider.NVIDIA -> copy(nvidiaModel = v)
        Provider.DEEPSEEK -> copy(deepseekModel = v)
    }

    /** Which provider translates: the chosen one if it has a key, otherwise Gemini first for whole-episode quality. */
    fun translatorProvider(): Provider? {
        val chosen = Provider.entries.firstOrNull { it.name == translator && key(it).isNotBlank() }
        return chosen ?: listOf(Provider.GEMINI, Provider.DEEPSEEK, Provider.NVIDIA).firstOrNull { key(it).isNotBlank() }
    }

    fun allFeeds(): List<Feed> = DEFAULT_FEEDS + customFeeds

    fun visibleFeeds(): List<Feed> = allFeeds().filter { it.url in enabledFeeds }
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(): Settings {
        val d = Settings()
        // Persist migration so old model IDs cannot reappear on subsequent launches.
        val oldDeepSeek = prefs.getString("deepseekModel", d.deepseekModel)!!
        val migratedDeepSeek = migrateLegacyDeepSeekModel(oldDeepSeek)
        if (migratedDeepSeek != oldDeepSeek) prefs.edit().putString("deepseekModel", migratedDeepSeek).apply()
        val oldGemini = prefs.getString("geminiModel", d.geminiModel)!!
        val upgradedOnce = prefs.getBoolean("geminiModelUpgradedV2", false)
        val migratedGemini = if (!upgradedOnce && oldGemini in AUTO_UPGRADE_GEMINI_MODELS) {
            DEFAULT_GEMINI_MODEL
        } else {
            migrateLegacyGeminiModel(oldGemini)
        }
        if (!upgradedOnce || migratedGemini != oldGemini) {
            prefs.edit()
                .putString("geminiModel", migratedGemini)
                .putBoolean("geminiModelUpgradedV2", true)
                .apply()
        }
        if (!prefs.contains("cycleStartEpochDay")) {
            prefs.edit().putLong("cycleStartEpochDay", LocalDate.now().toEpochDay()).apply()
        }
        val custom = JSONArray(prefs.getString("customFeeds", "[]"))
            .mapObjects { Feed(it.optString("title"), it.optString("url")) }
        return Settings(
            geminiKey = prefs.getString("geminiKey", d.geminiKey)!!,
            geminiModel = migratedGemini,
            nvidiaKey = prefs.getString("nvidiaKey", d.nvidiaKey)!!,
            nvidiaModel = prefs.getString("nvidiaModel", d.nvidiaModel)!!,
            deepseekKey = prefs.getString("deepseekKey", d.deepseekKey)!!,
            deepseekModel = migratedDeepSeek,
            translator = prefs.getString("translator", d.translator)!!,
            nightStartMinute = prefs.getInt("nightStartMinute", d.nightStartMinute),
            dayStartMinute = prefs.getInt("dayStartMinute", d.dayStartMinute),
            cycleStartEpochDay = prefs.getLong("cycleStartEpochDay", 0),
            fontSizeSp = prefs.getInt("fontSizeSp", d.fontSizeSp),
            showZh = prefs.getBoolean("showZh", d.showZh),
            loopEpisode = prefs.getBoolean("loopEpisode", d.loopEpisode),
            volumeBoostDb = prefs.getInt("volumeBoostDb", d.volumeBoostDb),
            enabledFeeds = prefs.getStringSet("enabledFeeds", d.enabledFeeds)!!.toSet(),
            customFeeds = custom,
        )
    }

    fun save(s: Settings) {
        prefs.edit()
            .putString("geminiKey", s.geminiKey).putString("geminiModel", s.geminiModel)
            .putString("nvidiaKey", s.nvidiaKey).putString("nvidiaModel", s.nvidiaModel)
            .putString("deepseekKey", s.deepseekKey).putString("deepseekModel", s.deepseekModel)
            .putString("translator", s.translator)
            .putInt("nightStartMinute", s.nightStartMinute).putInt("dayStartMinute", s.dayStartMinute)
            .putLong("cycleStartEpochDay", s.cycleStartEpochDay)
            .putInt("fontSizeSp", s.fontSizeSp).putBoolean("showZh", s.showZh)
            .putBoolean("loopEpisode", s.loopEpisode)
            .putInt("volumeBoostDb", s.volumeBoostDb)
            .putStringSet("enabledFeeds", s.enabledFeeds)
            .putString("customFeeds", s.customFeeds.toJsonArray { JSONObject().put("title", it.title).put("url", it.url) }.toString())
            .apply()
    }
}
