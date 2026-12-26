package com.agent2api.core

import com.agent2api.provider.ProviderChunk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** 缓存读数提取与流式 usage 合并（对照桌面 `protocol/usage.rs` 的别名表与「取第一个正数」口径）。 */
class UsageFieldsTest {

    private fun obj(text: String) = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun nestedZeroFallsBackToTopLevelAlias() {
        val usage = obj("""{"prompt_tokens_details":{"cached_tokens":0},"cache_read_input_tokens":4800}""")
        assertEquals(4800, UsageFields.cacheRead(usage))
    }

    @Test
    fun nestedPositiveWins() {
        val usage = obj("""{"prompt_tokens_details":{"cached_tokens":33},"input_tokens_details":{"cached_tokens":99},"cache_read_input_tokens":481}""")
        assertEquals(33, UsageFields.cacheRead(usage))
    }

    @Test
    fun numericStringsAreAccepted() {
        assertEquals(7, UsageFields.cacheRead(obj("""{"prompt_tokens_details":{"cached_tokens":"7"}}""")))
        assertEquals(12, UsageFields.cacheRead(obj("""{"prompt_cache_hit_tokens":"12"}""")))
    }

    @Test
    fun cacheCreationAliases() {
        assertEquals(50, UsageFields.cacheCreation(obj("""{"cache_creation_input_tokens":50}""")))
        assertEquals(9, UsageFields.cacheCreation(obj("""{"prompt_tokens_details":{"cache_write_tokens":9}}""")))
        assertEquals(0, UsageFields.cacheRead(obj("""{"cache_creation_input_tokens":50}""")))
    }

    @Test
    fun missingUsageYieldsZero() {
        assertEquals(0, UsageFields.cacheRead(obj("""{"prompt_tokens":10,"completion_tokens":2}""")))
        assertEquals(0, UsageFields.cacheCreation(obj("""{}""")))
    }

    @Test
    fun mergeUsageCarriesCacheFieldsAndKeepsPreviousWhenAbsent() {
        val first = mergeUsage(null, ProviderChunk.Usage(100, 5, 105, cacheReadTokens = 80, cacheCreationTokens = 20))
        assertEquals(80, first.cacheReadTokens)
        assertEquals(20, first.cacheCreationTokens)
        val second = mergeUsage(first, ProviderChunk.Usage(100, 9, null))
        assertEquals(9, second.completionTokens)
        assertEquals(105, second.totalTokens)
        assertEquals(80, second.cacheReadTokens)
        assertEquals(20, second.cacheCreationTokens)
        val third = mergeUsage(second, ProviderChunk.Usage(null, null, null, cacheReadTokens = 64))
        assertEquals(64, third.cacheReadTokens)
    }
}
