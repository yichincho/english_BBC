package com.yichincho.englishbbc.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class PricingTest {
    private val dec2026 = LocalDate.of(2026, 12, 28)
    private val jan2027 = LocalDate.of(2027, 1, 1)

    @Test fun parsesGeminiUsageIncludingThoughtsAndCachedInput() {
        val resp = JSONObject(
            """{"usageMetadata":{"promptTokenCount":10000,"cachedContentTokenCount":2000,"candidatesTokenCount":3000,"thoughtsTokenCount":1000}}"""
        )
        val usage = Pricing.parseGeminiUsage(resp)
        assertEquals(8000L, usage.inputTokens)
        assertEquals(2000L, usage.cachedInputTokens)
        assertEquals(4000L, usage.outputTokens)
    }

    @Test fun parsesOpenAiAndDeepSeekUsage() {
        val deepseek = JSONObject(
            """{"usage":{"prompt_tokens":5000,"prompt_cache_hit_tokens":1000,"completion_tokens":2000}}"""
        )
        val u = Pricing.parseOpenAiUsage(deepseek)
        assertEquals(4000L, u.inputTokens)
        assertEquals(1000L, u.cachedInputTokens)
        assertEquals(2000L, u.outputTokens)
    }

    @Test fun computesAccurateUsdCostsForGeminiModels() {
        val usage = TokenUsage(inputTokens = 1_000_000L, outputTokens = 1_000_000L)
        assertEquals(9.0, Pricing.costUsd(Provider.GEMINI, "gemini-helium", usage, dec2026), 1e-9)
        assertEquals(18.0, Pricing.costUsd(Provider.GEMINI, "gemini-4-neon", usage, dec2026), 1e-9)
        assertEquals(24.0, Pricing.costUsd(Provider.GEMINI, "gemini-4-carbon", usage, dec2026), 1e-9)
        assertEquals(4.5, Pricing.costUsd(Provider.GEMINI, "gemini-3.8-flash", usage, dec2026), 1e-9)
        assertEquals(9.0, Pricing.costUsd(Provider.GEMINI, "gemini-3.8-flash", usage, jan2027), 1e-9)
        assertEquals(2.8, Pricing.costUsd(Provider.GEMINI, "gemini-3.5-flash-lite", usage, dec2026), 1e-9)
        assertEquals(0.0, Pricing.costUsd(Provider.GEMINI, "gemma-4-31b-it", usage, dec2026), 1e-9)
    }

    @Test fun computesAccurateUsdCostsForDeepSeekAndNvidia() {
        val usage = TokenUsage(inputTokens = 1_000_000L, outputTokens = 1_000_000L)
        assertEquals(1.50, Pricing.costUsd(Provider.DEEPSEEK, "deepseek-flash", usage, dec2026), 1e-9)
        assertEquals(5.28, Pricing.costUsd(Provider.DEEPSEEK, "deepseek-v4-pro", usage, dec2026), 1e-9)
        assertEquals(0.0, Pricing.costUsd(Provider.NVIDIA, "z-ai/glm-5.3-flash", usage, dec2026), 1e-9)
    }

    @Test fun formatsUsdAndPersistsLibraryItemCosts() {
        assertEquals("$0.00", Pricing.fmtUsd(0.0))
        assertEquals("$0.0042", Pricing.fmtUsd(0.0042))
        assertEquals("$0.056", Pricing.fmtUsd(0.0562))
        assertEquals("$1.25", Pricing.fmtUsd(1.254))

        val ep = Episode("id1", "BBC", "Ep 1", 0L, 1800, "https://x/a.mp3", "", "")
        val item = LibraryItem(ep, 1L, hasTranscript = true, sentenceCount = 10, translatedCount = 10, transcribeCostUsd = 0.042, translateCostUsd = 0.085)
        val restored = libraryItemFromJson(item.toJson())
        assertEquals(0.042, restored.transcribeCostUsd, 1e-9)
        assertEquals(0.085, restored.translateCostUsd, 1e-9)
        assertEquals("費用：聽譯 $0.042 · 翻譯 $0.085 · 合計 $0.127 USD", Pricing.episodeCostSummary(restored))
    }
}
