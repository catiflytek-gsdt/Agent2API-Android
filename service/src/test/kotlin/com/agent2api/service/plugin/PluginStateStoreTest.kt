package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginStateStoreTest {

    @Test
    fun missingStateReturnsZeroRevision() {
        val value = PluginStateStore().get("officeace:login", "flow", 1)
        assertEquals(0L, (value["revision"] as JsonPrimitive).long)
        assertTrue((value["compatible"] as JsonPrimitive).boolean)
        assertTrue(value["value"] is JsonNull)
    }

    @Test
    fun compareExchangeGuardsRevision() {
        val state = PluginStateStore()
        val first = state.compareExchange("officeace:login", "flow", 1, 0, JsonPrimitive("abc"), 60_000)
        assertTrue((first["updated"] as JsonPrimitive).boolean)
        val revision = (first["revision"] as JsonPrimitive).long
        assertEquals("abc", (state.get("officeace:login", "flow", 1)["value"] as JsonPrimitive).content)

        val stale = state.compareExchange("officeace:login", "flow", 1, 0, JsonPrimitive("zzz"), 60_000)
        assertFalse((stale["updated"] as JsonPrimitive).boolean)
        assertEquals(revision, (stale["revision"] as JsonPrimitive).long)
        assertEquals("abc", (state.get("officeace:login", "flow", 1)["value"] as JsonPrimitive).content)
    }

    @Test
    fun namespacesAreIsolated() {
        val state = PluginStateStore()
        state.compareExchange("qoder:login", "k", 1, 0, JsonPrimitive(1), 60_000)
        assertTrue(state.get("officeace:login", "k", 1)["value"] is JsonNull)
    }
}
