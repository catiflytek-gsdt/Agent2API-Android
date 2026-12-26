package com.agent2api.provider.openai

import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderUsage

/** 非流式结果在流式路径里回放成一个 Usage chunk；缓存字段只在有读数时带出。 */
internal fun ProviderUsage.asChunk(): ProviderChunk.Usage = ProviderChunk.Usage(
    promptTokens = promptTokens,
    completionTokens = completionTokens,
    totalTokens = totalTokens,
    cacheReadTokens = cacheReadTokens.takeIf { it > 0 },
    cacheCreationTokens = cacheCreationTokens.takeIf { it > 0 },
)
