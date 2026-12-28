package com.yichincho.englishbbc.data

import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale

/** Token counts returned by Gemini (`usageMetadata`) or OpenAI-compatible APIs (`usage`). */
data class TokenUsage(
    val inputTokens: Long = 0L,
    val cachedInputTokens: Long = 0L,
    val outputTokens: Long = 0L,
) {
    val isEmpty: Boolean get() = inputTokens <= 0L && cachedInputTokens <= 0L && outputTokens <= 0L

    operator fun plus(other: TokenUsage) = TokenUsage(
        inputTokens = inputTokens + other.inputTokens,
        cachedInputTokens = cachedInputTokens + other.cachedInputTokens,
        outputTokens = outputTokens + other.outputTokens,
    )
}

/** Official standard paid-tier rates in USD per 1,000,000 tokens. */
data class ModelRate(
    val inputPerMillion: Double,
    val outputPerMillion: Double,
    val cachedInputPerMillion: Double = inputPerMillion * 0.1,
)

/**
 * USD cost estimation based on official API rate cards (checked 2026-12-28):
 * - Gemini (aistudio.google.com/docs/pricing): unified input rate (text/audio/image/video); output includes thinking tokens.
 *   - gemini-4-carbon: $4.00 / $20.00 (cached $0.20)
 *   - gemini-4-neon: $3.00 / $15.00 (cached $0.15)
 *   - gemini-helium / gemini-4-hydrogen: $1.50 / $7.50 (cached $0.075)
 *   - gemini-3.8-flash / gemini-3.6-flash: $0.75 / $3.75 through 2026-12-31, $1.50 / $7.50 from 2027-01-01
 *   - gemini-3.5-flash-lite / gemini-3.1-flash-lite: $0.30 / $2.50 (cached $0.03)
 *   - gemma-*: $0.00 / $0.00
 * - DeepSeek (api-docs.deepseek.com/quick_start/pricing, standard peak USD):
 *   - deepseek-flash: $0.30 / $1.20 (cached $0.006)
 *   - deepseek-v4-pro: $1.32 / $3.96 (cached $0.044)
 * - NVIDIA build.nvidia.com Free Endpoints: $0.00 / $0.00
 */
object Pricing {
    private val FLASH_RATE_INCREASE_DATE: LocalDate = LocalDate.of(2027, 1, 1)

    fun rateFor(provider: Provider, model: String, date: LocalDate = LocalDate.now()): ModelRate {
        val m = model.lowercase(Locale.US).trim()
        return when (provider) {
            Provider.NVIDIA -> ModelRate(0.0, 0.0, 0.0)
            Provider.DEEPSEEK -> when {
                "pro" in m -> ModelRate(1.32, 3.96, 0.044)
                else -> ModelRate(0.30, 1.20, 0.006)
            }
            Provider.GEMINI -> when {
                m.startsWith("gemma") -> ModelRate(0.0, 0.0, 0.0)
                "carbon" in m -> ModelRate(4.00, 20.00, 0.20)
                "neon" in m -> ModelRate(3.00, 15.00, 0.15)
                "helium" in m || "hydrogen" in m -> ModelRate(1.50, 7.50, 0.075)
                "flash-lite" in m -> ModelRate(0.30, 2.50, 0.03)
                "3.8-flash" in m || "3.7-flash" in m || "3.6-flash" in m -> {
                    if (!date.isBefore(FLASH_RATE_INCREASE_DATE)) ModelRate(1.50, 7.50, 0.15)
                    else ModelRate(0.75, 3.75, 0.075)
                }
                "pro" in m -> ModelRate(3.00, 15.00, 0.15)
                "flash" in m -> {
                    if (!date.isBefore(FLASH_RATE_INCREASE_DATE)) ModelRate(1.50, 7.50, 0.15)
                    else ModelRate(0.75, 3.75, 0.075)
                }
                else -> ModelRate(1.50, 7.50, 0.075)
            }
        }
    }

    fun costUsd(provider: Provider, model: String, usage: TokenUsage, date: LocalDate = LocalDate.now()): Double {
        if (usage.isEmpty) return 0.0
        val r = rateFor(provider, model, date)
        return (usage.inputTokens * r.inputPerMillion +
            usage.cachedInputTokens * r.cachedInputPerMillion +
            usage.outputTokens * r.outputPerMillion) / 1_000_000.0
    }

    /** Parses Gemini `generateContent` `usageMetadata`. Output includes thinking tokens per Google billing. */
    fun parseGeminiUsage(response: JSONObject): TokenUsage {
        val u = response.optJSONObject("usageMetadata") ?: return TokenUsage()
        val totalPrompt = u.optLong("promptTokenCount", 0L).coerceAtLeast(0L)
        val cached = u.optLong("cachedContentTokenCount", 0L).coerceIn(0L, totalPrompt)
        val nonCached = (totalPrompt - cached).coerceAtLeast(0L)
        val candidates = u.optLong("candidatesTokenCount", 0L).coerceAtLeast(0L)
        val thoughts = u.optLong("thoughtsTokenCount", 0L).coerceAtLeast(0L)
        return TokenUsage(inputTokens = nonCached, cachedInputTokens = cached, outputTokens = candidates + thoughts)
    }

    /** Parses OpenAI-compatible `usage` (DeepSeek / NVIDIA). */
    fun parseOpenAiUsage(response: JSONObject): TokenUsage {
        val u = response.optJSONObject("usage") ?: return TokenUsage()
        val totalPrompt = u.optLong("prompt_tokens", 0L).coerceAtLeast(0L)
        val cached = u.optLong("prompt_cache_hit_tokens", -1L).takeIf { it >= 0L }
            ?: u.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens", 0L)
            ?: 0L
        val clampedCached = cached.coerceIn(0L, totalPrompt)
        val nonCached = (totalPrompt - clampedCached).coerceAtLeast(0L)
        val completion = u.optLong("completion_tokens", 0L).coerceAtLeast(0L)
        return TokenUsage(inputTokens = nonCached, cachedInputTokens = clampedCached, outputTokens = completion)
    }

    /** Formats a USD amount clearly for mobile UI (keeps sub-cent precision). */
    fun fmtUsd(usd: Double): String = when {
        usd <= 0.0 -> "$0.00"
        usd < 0.01 -> String.format(Locale.US, "$%.4f", usd)
        usd < 1.0 -> String.format(Locale.US, "$%.3f", usd)
        else -> String.format(Locale.US, "$%.2f", usd)
    }

    /** One-line breakdown for an episode's transcription + translation cost in USD, or empty if unrecorded. */
    fun episodeCostSummary(item: LibraryItem): String {
        if (!item.hasCost) return ""
        val parts = mutableListOf<String>()
        if (item.transcribeCostUsd > 0.0 || item.hasTranscript) {
            parts += "聽譯 ${fmtUsd(item.transcribeCostUsd)}"
        }
        if (item.translateCostUsd > 0.0 || item.translationComplete) {
            parts += "翻譯 ${fmtUsd(item.translateCostUsd)}"
        }
        parts += "合計 ${fmtUsd(item.totalCostUsd)} USD"
        return "費用：" + parts.joinToString(" · ")
    }
}
