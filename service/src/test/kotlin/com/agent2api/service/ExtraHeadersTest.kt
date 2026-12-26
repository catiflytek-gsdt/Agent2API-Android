package com.agent2api.service

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraHeadersTest {

    @Test
    fun parsesColonAndEqualsLinesIgnoringBlankAndComments() {
        val parsed = ExtraHeaders.parse(
            """
            # 注释
            x-api-key: sk-123

            api-key = abc
            Authorization:Bearer t-1
            """.trimIndent(),
        )
        assertEquals("sk-123", (parsed["x-api-key"] as JsonPrimitive).content)
        assertEquals("abc", (parsed["api-key"] as JsonPrimitive).content)
        assertEquals("Bearer t-1", (parsed["Authorization"] as JsonPrimitive).content)
        assertEquals(3, parsed.size)
    }

    @Test
    fun lastDuplicateWinsAndInvalidLinesAreDropped() {
        val parsed = ExtraHeaders.parse("X-A: 1\nX-A: 2\nno-separator\n: empty-name")
        assertEquals("2", (parsed["X-A"] as JsonPrimitive).content)
        assertEquals(1, parsed.size)
    }

    @Test
    fun formatRoundTripsBackToText() {
        val json = buildJsonObject {
            put("x-api-key", JsonPrimitive("sk-1"))
            put("api-key", JsonPrimitive("k2"))
        }
        val text = ExtraHeaders.format(json)
        assertTrue(text.contains("x-api-key: sk-1"))
        assertEquals(json, ExtraHeaders.parse(text))
        assertEquals("", ExtraHeaders.format(buildJsonObject { }))
        assertEquals("", ExtraHeaders.format(null))
    }
}
