package com.agent2api.service.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PluginReleaseCatalogTest {

    @Test
    fun splitsProviderIdAndVersionFromAssetName() {
        assertEquals(
            "trae" to "0.1.4",
            PluginReleaseCatalog.splitAssetName("agent2api-wasm-trae-0.1.4-wasm32-unknown-unknown.zip"),
        )
        assertEquals(
            "modelscope-intl" to "1.2.0",
            PluginReleaseCatalog.splitAssetName("agent2api-wasm-modelscope-intl-1.2.0-wasm32-unknown-unknown.zip"),
        )
        assertNull(PluginReleaseCatalog.splitAssetName("agent2api-providers-3.6.2-x86_64-pc-windows-msvc.zip"))
    }

    @Test
    fun keepsOnlyWasmAssetsAndPicksLatestPerProvider() {
        val json = """
            [
              {
                "tag_name": "v3.6.1",
                "assets": [
                  { "name": "agent2api-wasm-trae-0.1.3-wasm32-unknown-unknown.zip", "browser_download_url": "https://example.test/trae-0.1.3.zip" },
                  { "name": "agent2api-providers-3.6.1-x86_64-unknown-linux-gnu.zip", "browser_download_url": "https://example.test/linux.zip" }
                ]
              },
              {
                "tag_name": "v3.6.2",
                "assets": [
                  { "name": "agent2api-wasm-trae-0.1.4-wasm32-unknown-unknown.zip", "browser_download_url": "https://example.test/trae-0.1.4.zip" },
                  { "name": "agent2api-wasm-catpaw-0.2.0-wasm32-unknown-unknown.zip", "browser_download_url": "https://example.test/catpaw-0.2.0.zip" }
                ]
              }
            ]
        """.trimIndent()

        val assets = PluginReleaseCatalog.parse(json)
        assertEquals(listOf("catpaw", "trae", "trae"), assets.map { it.providerId }.sorted())

        val latest = PluginReleaseCatalog.latestPerProvider(assets)
        assertEquals(setOf("trae", "catpaw"), latest.keys)
        assertEquals("0.1.4", latest["trae"]?.version)
        assertEquals("https://example.test/trae-0.1.4.zip", latest["trae"]?.url)
        assertEquals("0.2.0", latest["catpaw"]?.version)
    }

    @Test
    fun comparesSemanticVersions() {
        org.junit.Assert.assertTrue(PluginReleaseCatalog.isNewer("0.1.3", "0.1.4"))
        org.junit.Assert.assertTrue(PluginReleaseCatalog.isNewer("0.1.9", "0.1.10"))
        org.junit.Assert.assertTrue(PluginReleaseCatalog.isNewer("1.0", "1.0.1"))
        org.junit.Assert.assertFalse(PluginReleaseCatalog.isNewer("0.1.4", "0.1.4"))
        org.junit.Assert.assertFalse(PluginReleaseCatalog.isNewer("1.2.0", "1.1.9"))
    }
}
