package com.yichincho.englishbbc.data

import org.junit.Assert.assertEquals
import org.junit.Test

class WholeEpisodeTranslationTest {
    @Test fun parsesStandardItemsObject() {
        val raw = """{"items":[{"i":0,"zh":"大家好。","words":[{"en":"welcome","zh":"歡迎"}],"v":["welcome"]},{"i":1,"zh":"今天是新聞時間。","words":[],"v":["is"]}]}"""
        val items = parseTranslationItems(raw)
        assertEquals(2, items.size)
        assertEquals(0, items[0].getInt("i"))
        assertEquals("大家好。", items[0].getString("zh"))
        assertEquals(1, items[1].getInt("i"))
    }

    @Test fun rescuesCompletedItemsWhenTruncatedMidResponse() {
        val raw = """
            ```json
            {"items":[
              {"i":0,"zh":"第一句翻譯。","words":[{"en":"briefing","zh":"簡報"}],"v":["is"]},
              {"i":1,"zh":"第二句翻譯，裡面有大括號 {ok} 也不會壞。","words":[],"v":["works"]},
              {"i":2,"zh":"第三句輸出到一半被截斷
        """.trimIndent()
        val items = parseTranslationItems(raw)
        assertEquals(2, items.size)
        assertEquals(0, items[0].getInt("i"))
        assertEquals("第一句翻譯。", items[0].getString("zh"))
        assertEquals(1, items[1].getInt("i"))
        assertEquals("第二句翻譯，裡面有大括號 {ok} 也不會壞。", items[1].getString("zh"))
    }

    @Test fun stripsThinkingBlockBeforeRescuingTruncatedItems() {
        val raw = """<think>Example: {"items":[{"i":99,"zh":"draft"}]}</think>{"items":[{"i":0,"zh":"正式翻譯","words":[],"v":["say"]},{"i":1,"zh":"截斷"""
        val items = parseTranslationItems(raw)
        assertEquals(1, items.size)
        assertEquals(0, items[0].getInt("i"))
        assertEquals("正式翻譯", items[0].getString("zh"))
    }

    @Test fun parsesBareArrayFallback() {
        val raw = """[{"i":0,"zh":"單純陣列。","words":[],"v":[]}]"""
        val items = parseTranslationItems(raw)
        assertEquals(1, items.size)
        assertEquals("單純陣列。", items[0].getString("zh"))
    }

    @Test fun migratesRetiredGeminiModelsAndKeepsStrongerOnes() {
        assertEquals("gemini-helium", Settings().geminiModel)
        assertEquals("gemini-helium", migrateLegacyGeminiModel("gemini-3.7-flash"))
        assertEquals("gemini-helium", migrateLegacyGeminiModel("gemini-2.5-pro"))
        assertEquals("gemini-4-neon", migrateLegacyGeminiModel("gemini-4-neon"))
        assertEquals("gemini-4-carbon", migrateLegacyGeminiModel("gemini-4-carbon"))
        assertEquals("gemini-3.8-flash", migrateLegacyGeminiModel("gemini-3.8-flash"))
    }

    @Test fun autoTranslatorPrefersGeminiWhenAvailableAndRespectsExplicitChoice() {
        val allKeys = Settings(geminiKey = "g", deepseekKey = "d", nvidiaKey = "n", translator = "auto")
        assertEquals(Provider.GEMINI, allKeys.translatorProvider())

        val explicitDeepSeek = allKeys.copy(translator = Provider.DEEPSEEK.name)
        assertEquals(Provider.DEEPSEEK, explicitDeepSeek.translatorProvider())

        val noGemini = Settings(deepseekKey = "d", nvidiaKey = "n", translator = "auto")
        assertEquals(Provider.DEEPSEEK, noGemini.translatorProvider())
    }
}
