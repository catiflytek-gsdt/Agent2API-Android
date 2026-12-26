package com.agent2api.service

import com.agent2api.provider.ProviderConfig
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountProbeTest {

    @Test
    fun rejectsAccountWithoutApiKeyBeforeAnyRequest() = runTest {
        val result = AccountProbe.probe(buildJsonObject { }, ProviderConfig(providerId = "openai"))
        assertFalse(result.ok)
        assertTrue(result.message!!.contains("API Key"))
    }

    @Test
    fun rejectsBlankApiKey() = runTest {
        val result = AccountProbe.probe(
            buildJsonObject { put("apiKey", "  ") },
            ProviderConfig(providerId = "openai"),
        )
        assertFalse(result.ok)
    }
}
