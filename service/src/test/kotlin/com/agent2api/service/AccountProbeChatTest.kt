package com.agent2api.service

import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ChatRequestPlan
import com.agent2api.provider.ModelDescriptor
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderCapabilities
import com.agent2api.provider.ProviderCategory
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ProviderId
import com.agent2api.provider.ProviderMetadata
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ValidationResult
import com.agent2api.provider.UpstreamErrorClass
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「试聊」探针：验证的不只是鉴权，而是从适配器到上游的整条请求链路。
 */
class AccountProbeChatTest {

    private class FakeAdapter(
        private val response: ProviderResponse = ProviderResponse("pong"),
        private val failure: Throwable? = null,
    ) : ProviderAdapter {
        var lastRequest: ChatRequest? = null
        var lastContext: ProviderContext? = null

        override val metadata = ProviderMetadata(
            id = ProviderId("fake"),
            displayName = "Fake",
            category = ProviderCategory.CUSTOM,
            capabilities = ProviderCapabilities(),
        )

        override suspend fun listModels(ctx: ProviderContext): List<ModelDescriptor> = emptyList()

        override suspend fun validateCredentials(
            credentials: ProviderCredentials,
            config: ProviderConfig,
        ): ValidationResult = ValidationResult(true, "ok")

        override suspend fun buildChatRequest(req: ChatRequest, ctx: ProviderContext): ChatRequestPlan {
            error("chatCompletion 路径不应调用 buildChatRequest")
        }

        override suspend fun streamChat(req: ChatRequest, ctx: ProviderContext) = emptyFlow<ProviderChunk>()

        override suspend fun chatCompletion(req: ChatRequest, ctx: ProviderContext): ProviderResponse {
            lastRequest = req
            lastContext = ctx
            failure?.let { throw it }
            return response
        }

        override fun classifyError(status: Int, body: String, headers: Map<String, String>): UpstreamErrorClass =
            UpstreamErrorClass.Fatal(status, message = body)
    }

    private val credentials = JsonObject(mapOf("apiKey" to JsonPrimitive("sk-test")))

    @Test
    fun sendsPingAndReturnsUpstreamText() = runBlocking {
        val adapter = FakeAdapter(ProviderResponse("pong"))
        val result = AccountProbe.chatWith(
            accountId = 7,
            credentials = credentials,
            config = ProviderConfig(providerId = "fake"),
            adapter = adapter,
            model = "gpt-4o-mini",
        )

        assertTrue(result.message ?: "", result.ok)
        assertEquals("回复：pong", result.message)

        val request = adapter.lastRequest
        assertEquals("gpt-4o-mini", request?.model)
        assertEquals(false, request?.stream)
        val body = request?.payload
        assertEquals("gpt-4o-mini", body?.get("model")?.jsonPrimitive?.content)
        val messages = body?.get("messages")
        assertTrue("请求体里应包含 ping 提示词：$messages", messages.toString().contains("ping"))
        assertEquals(7L, adapter.lastContext?.accountId)
    }

    @Test
    fun rejectsBlankModelWithoutCallingUpstream() = runBlocking {
        val adapter = FakeAdapter()
        val result = AccountProbe.chatWith(
            accountId = 1,
            credentials = credentials,
            config = ProviderConfig(providerId = "fake"),
            adapter = adapter,
            model = "   ",
        )

        assertFalse(result.ok)
        assertEquals("请先填写要测试的模型名", result.message)
        assertNull(adapter.lastRequest)
    }

    @Test
    fun surfacesUpstreamFailureMessage() = runBlocking {
        val adapter = FakeAdapter(failure = IllegalStateException("401 invalid token"))
        val result = AccountProbe.chatWith(
            accountId = 2,
            credentials = credentials,
            config = ProviderConfig(providerId = "fake"),
            adapter = adapter,
            model = "gpt-4o-mini",
        )

        assertFalse(result.ok)
        assertEquals("401 invalid token", result.message)
    }

    @Test
    fun emptyContentCountsAsSuccess() = runBlocking {
        val adapter = FakeAdapter(ProviderResponse(content = null))
        val result = AccountProbe.chatWith(
            accountId = 3,
            credentials = credentials,
            config = ProviderConfig(providerId = "fake"),
            adapter = adapter,
            model = "gpt-4o-mini",
        )

        assertTrue(result.message ?: "", result.ok)
        assertEquals("上游返回空内容（请求本身成功）", result.message)
    }
}
