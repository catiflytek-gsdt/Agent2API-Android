package com.agent2api.core

import com.agent2api.provider.DecisionProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 决策协议：入站校验、Decisions↔System One 双向请求与响应翻译。 */
class DecisionProtocolTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private val decisionsBody = json(
        """{"model":"gpt-test","input":{"messages":[{"role":"user","content":"今天天气"}]},""" +
            """"questions":[{"name":"pick_skill","type":"choice","instructions":"选择要执行的技能",""" +
            """"choices":[{"value":"search_web","label":"联网搜索"},{"value":"calc","label":"计算"}]},""" +
            """{"name":"use_web","type":"predicate","instructions":"是否需要联网"}]}""",
    )

    private val systemOneBody = json(
        """{"model":"gpt-test","state":{"messages":[{"role":"user","content":"今天天气"}]},""" +
            """"questions":{"pick_skill":{"type":"choice","instructions":"选择技能","criteria":["search_web","calc"]},""" +
            """"use_web":{"type":"noul","instructions":"是否需要联网"}}}""",
    )

    @Test
    fun decisionsToSystemOneTranslatesStateAndQuestions() {
        val out = DecisionProtocolCodec.translateRequest(
            decisionsBody,
            DecisionProtocol.DECISIONS,
            DecisionProtocol.SYSTEM_ONE,
            "gpt-upstream",
        )

        assertEquals("gpt-upstream", out.payload["model"]?.jsonPrimitive?.content)
        assertNotNull(out.payload["state"])
        val questions = out.payload["questions"]?.jsonObject
        assertNotNull(questions)
        assertEquals(setOf("pick_skill", "use_web"), questions!!.keys)
        assertEquals("choice", questions["pick_skill"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals("noul", questions["use_web"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun systemOneToDecisionsTranslatesQuestionsArray() {
        val out = DecisionProtocolCodec.translateRequest(
            systemOneBody,
            DecisionProtocol.SYSTEM_ONE,
            DecisionProtocol.DECISIONS,
            "gpt-upstream",
        )

        assertEquals("gpt-upstream", out.payload["model"]?.jsonPrimitive?.content)
        assertNotNull(out.payload["input"])
        val questions = out.payload["questions"]?.jsonArray
        assertNotNull(questions)
        assertEquals(2, questions!!.size)
    }

    @Test
    fun passthroughResponseRewritesRequestedModel() {
        val body = json(
            """{"model":"gpt-upstream","answers":[{"type":"choice","name":"pick_skill","choice":"search_web"}],""" +
                """"usage":{"input_tokens":7,"output_tokens":2}}""",
        )
        val out = DecisionProtocolCodec.translateResponse(
            body,
            DecisionContext.passthrough(DecisionProtocol.DECISIONS),
            "gpt-test",
        )
        assertEquals("gpt-test", out["model"]?.jsonPrimitive?.content)
        assertTrue(out["answers"] != null)
    }

    @Test
    fun decisionsResponseToSystemOneAnswers() {
        val body = json(
            """{"answers":[{"type":"choice","name":"pick_skill","choice":"search_web","confidence":0.87},""" +
                """{"type":"predicate","name":"use_web","probability":0.42}]}""",
        )
        val context = DecisionContext(DecisionProtocol.SYSTEM_ONE, DecisionProtocol.DECISIONS)
        val out = DecisionProtocolCodec.translateResponse(body, context, "gpt-test")
        val answers = out["answers"]?.jsonObject
        assertNotNull(answers)
        assertEquals("choice", answers!!["pick_skill"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals(0.42, answers["use_web"]?.jsonObject?.get("noul")?.jsonPrimitive?.content?.toDouble() ?: -1.0, 0.0001)
    }

    @Test
    fun rejectsPayloadsWithUnknownQuestionTypes() {
        val bad = json(
            """{"model":"m","input":{"messages":[{"role":"user","content":"x"}]},""" +
                """"questions":[{"name":"q","type":"mystery","instructions":"x"}]}""",
        )
        try {
            DecisionProtocolCodec.validate(DecisionProtocol.DECISIONS, bad)
            fail("应当拒绝未知题型")
        } catch (expected: DecisionProtocolException) {
            assertTrue(expected.message!!.contains("type"))
        }
    }
}
