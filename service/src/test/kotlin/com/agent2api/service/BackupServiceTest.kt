package com.agent2api.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupServiceTest {

    @Test
    fun `parses accounts keys configs bindings and settings`() {
        val text = """
            {
              "format": "agent2api.backup",
              "version": 1,
              "exportedAt": 1700000000000,
              "accounts": [
                {"provider": "openai-compat", "name": "主账号", "priority": 2, "enabled": true,
                 "credentials": {"apiKey": "sk-1", "baseUrl": "https://api.example.com"}}
              ],
              "apiKeys": [
                {"name": "手机", "key": "a2a-abc", "enabled": true, "expiresAt": 1800000000000,
                 "scopeModels": ["gpt-4o", "gpt-4o-mini"]},
                {"name": "无范围", "key": "a2a-def", "enabled": false, "expiresAt": "", "scopeModels": []}
              ],
              "providerConfigs": [
                {"providerId": "my-gateway", "displayName": "自建", "enabled": true,
                 "baseUrl": "https://gw.example.com", "settings": {"chatPath": "/v1/chat/completions"}}
              ],
              "modelBindings": [
                {"model": "gpt-4o", "provider": "openai-compat", "upstreamModel": "gpt-4o-2024-08-06",
                 "enabled": true, "priority": 3}
              ],
              "settings": {"logs.retentionDays": "14", "defaultModel": "gpt-4o", "server.port": "3065"}
            }
        """.trimIndent()

        val backup = BackupService.parse(text)

        assertEquals(1, backup.accounts.size)
        assertEquals("主账号", backup.accounts[0].name)
        assertEquals(2, backup.accounts[0].priority)
        assertEquals("sk-1", backup.accounts[0].credentials["apiKey"].toString().trim('"'))

        assertEquals(2, backup.keys.size)
        assertEquals(listOf("gpt-4o", "gpt-4o-mini"), backup.keys[0].scopeModels)
        assertNull(backup.keys[1].scopeModels)
        assertNull(backup.keys[1].expiresAt)

        assertEquals("https://gw.example.com", backup.providerConfigs.single().baseUrl)
        assertEquals("gpt-4o-2024-08-06", backup.bindings.single().upstreamModel)
        assertEquals("14", backup.settings["logs.retentionDays"])
        assertEquals("gpt-4o", backup.settings["defaultModel"])
    }

    @Test
    fun `rejects wrong format and invalid json`() {
        val wrongFormat = runCatching { BackupService.parse("""{"format":"other"}""") }
        assertTrue(wrongFormat.exceptionOrNull() is IllegalArgumentException)
        assertEquals("不是 Agent2API 配置备份", wrongFormat.exceptionOrNull()?.message)

        val invalid = runCatching { BackupService.parse("{oops") }
        assertEquals("备份文件不是有效 JSON", invalid.exceptionOrNull()?.message)
    }

    @Test
    fun `applies defaults for sparse backup files`() {
        val backup = BackupService.parse("""{"format":"agent2api.backup"}""")

        assertTrue(backup.accounts.isEmpty())
        assertTrue(backup.keys.isEmpty())
        assertTrue(backup.providerConfigs.isEmpty())
        assertTrue(backup.bindings.isEmpty())
        assertTrue(backup.settings.isEmpty())
    }
}
