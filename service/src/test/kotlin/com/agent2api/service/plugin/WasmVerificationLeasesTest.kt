package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** `verification.lease.*` 租约登记（对齐桌面 `wasm/verification.rs` 的 open/check/close 语义）。 */
class WasmVerificationLeasesTest {

    @Test
    fun openCheckCloseLifecycle() {
        var now = 1_000L
        val leases = WasmVerificationLeases(now = { now }, nextId = { "lease-1" })
        val opened = leases.open(20_000L)
        assertEquals("lease-1", opened["requestId"]!!.jsonPrimitive.content)
        assertEquals(21_000L, opened["expiresAt"]!!.jsonPrimitive.long)
        assertEquals(20_000L, opened["remainingMs"]!!.jsonPrimitive.long)

        val pending = leases.check("lease-1")
        assertTrue(pending["valid"]!!.jsonPrimitive.boolean)
        assertEquals("pending", pending["status"]!!.jsonPrimitive.content)
        assertEquals(20_000L, pending["remainingMs"]!!.jsonPrimitive.long)

        now += 5_000L
        assertEquals(15_000L, leases.check("lease-1")["remainingMs"]!!.jsonPrimitive.long)

        assertTrue(leases.close("lease-1")["closed"]!!.jsonPrimitive.boolean)
        val closed = leases.check("lease-1")
        assertFalse(closed["valid"]!!.jsonPrimitive.boolean)
        assertEquals("closed", closed["status"]!!.jsonPrimitive.content)
        assertFalse(leases.close("lease-1")["closed"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun ttlIsBoundedAndLeaseExpires() {
        var now = 0L
        val leases = WasmVerificationLeases(now = { now }, nextId = { "lease-2" })
        val opened = leases.open(999_999L)
        assertEquals(50_000L, opened["remainingMs"]!!.jsonPrimitive.long)
        assertEquals(50_000L, opened["expiresAt"]!!.jsonPrimitive.long)

        now = 50_001L
        val expired = leases.check("lease-2")
        assertFalse(expired["valid"]!!.jsonPrimitive.boolean)
        assertEquals("expired", expired["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun unknownLeaseIsInvalidAndBadTtlRejected() {
        val leases = WasmVerificationLeases(now = { 0L }, nextId = { "lease-3" })
        val unknown = leases.check("nope")
        assertFalse(unknown["valid"]!!.jsonPrimitive.boolean)
        assertEquals("expired", unknown["status"]!!.jsonPrimitive.content)

        for (ttl in listOf(0L, -1L)) {
            val thrown = assertThrows(PluginCallException::class.java) { leases.open(ttl) }
            assertEquals("bad_params", thrown.error.code)
        }
    }
}
