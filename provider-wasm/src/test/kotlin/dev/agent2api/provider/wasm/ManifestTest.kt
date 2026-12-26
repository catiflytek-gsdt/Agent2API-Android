package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ManifestTest {
    private val sample = """
        {
          "id": "agent2api-wasm-demo",
          "name": "Demo",
          "description": "示例插件",
          "version": "1.2.3",
          "protocol": 1,
          "providers": [
            {"id": "demo", "label": "Demo", "order": 7, "default_enabled": false},
            {"id": "demo-intl", "label": "Demo Intl", "order": 8, "default_enabled": true}
          ],
          "entry": {"wasm32-unknown-unknown": "demo.wasm"},
          "icons": "assets"
        }
    """.trimIndent()

    @Test
    fun parsesProvidersEntryAndIconDirectory() {
        val manifest = PackManifest.parse(Json.parseToJsonElement(sample) as JsonObject, "fallback")
        assertEquals("agent2api-wasm-demo", manifest.id)
        assertEquals(1, manifest.protocol)
        assertEquals("demo.wasm", manifest.wasmFile)
        assertEquals("assets", manifest.iconDir)
        assertEquals(listOf("demo", "demo-intl"), manifest.providers.map { it.id })
        assertEquals(false, manifest.providers.first().defaultEnabled)
    }

    @Test
    fun desktopOnlyCapabilitiesAreDeclaredAsCompatibilityShims() {
        val shim = WasmSpec(
            1,
            listOf("native.helpers.v1", "desktop.credentials.v1", "desktop.launch.v1", "credential.kiro-external-refresh.v1"),
            emptyList(),
            emptyList(),
        )
        assertTrue(shim.missingCapabilities().isEmpty())

        // geetest/alicom4/阿里云三类人机验证与短信链路的人机验证均已由宿主实现
        // （LoginCaptcha + LoginInteractions + PluginSmsLogin），仍缺的是设备码登录。
        val unsupported = WasmSpec(
            1,
            listOf("desktop.credentials.v1", "login.device.v1"),
            emptyList(),
            emptyList(),
        )
        assertEquals(listOf("login.device.v1"), unsupported.missingCapabilities())

        // 托管登录与本机回环回调由宿主真正实现（见 PluginLoginHost / KiroLogin），不再是占位能力。
        val managed = WasmSpec(1, listOf("login.managed.v1", "login.loopback.v1"), emptyList(), emptyList())
        assertTrue(managed.missingCapabilities().isEmpty())
    }

    @Test
    fun capabilityReportSeparatesPlaceholdersFromMissing() {
        val spec = WasmSpec(
            1,
            listOf("native.helpers.v1", "login.loopback.v1", "login.device.v1"),
            emptyList(),
            emptyList(),
        )
        val report = spec.capabilityReport()
        assertEquals(
            listOf(
                CapabilityState.Placeholder,
                CapabilityState.Supported,
                CapabilityState.Missing,
            ),
            report.map { it.state },
        )
        assertEquals("桌面端外部程序/本地工具能力，安卓没有对应子系统", report[0].note)
        assertNull(report[1].note)
        assertEquals("安卓宿主未实现", report[2].note)
    }

    @Test
    fun monkeycodeCapabilitiesUnlockChatButKeepManagedTaskAsShim() {
        // MonkeyCode / MonkeyCode Intl 的 requires：计算验证已由宿主实现（MonkeycodeCap），
        // 托管任务服务桌面端同样没有开放执行 ABI，只作为兼容占位登记。
        val spec = WasmSpec(
            1,
            listOf("http.managed-task.v1", "crypto.monkeycode-cap.v1"),
            emptyList(),
            emptyList(),
        )
        assertTrue(spec.missingCapabilities().isEmpty())
        assertEquals(
            listOf(CapabilityState.Placeholder, CapabilityState.Supported),
            spec.capabilityReport().map { it.state },
        )
        assertEquals(
            "MonkeyCode 托管任务服务在桌面端也未开放执行 ABI，安卓同样只放开能力协商，任务流不可用",
            spec.capabilityReport()[0].note,
        )
        assertNull(spec.capabilityReport()[1].note)
    }

    @Test
    fun zcodeCapabilitiesUnlockPlanPoolChannel() {
        // zcode / zcode-intl 套餐池通道依赖协议转换（protocol.convert.v1）与领取验证租约；
        // 两者都由宿主真正实现（WasmProtocolConverters / WasmVerificationLeases）。
        val spec = WasmSpec(
            1,
            listOf("protocol.convert.v1", "verification.account.v1", "verification.claim.v1"),
            emptyList(),
            emptyList(),
        )
        assertTrue(spec.missingCapabilities().isEmpty())
        assertEquals(
            listOf(CapabilityState.Supported, CapabilityState.Supported, CapabilityState.Supported),
            spec.capabilityReport().map { it.state },
        )
    }

    @Test
    fun defaultsWasmFileNameFromPackId() {
        val manifest = PackManifest.parse(Json.parseToJsonElement("""{"id":"agent2api-wasm-x"}""") as JsonObject)
        assertEquals("x.wasm", manifest.wasmFile)
        assertNull(manifest.iconDir)
        assertTrue(manifest.providers.isEmpty())
        assertEquals(1, manifest.protocol)
    }

    @Test
    fun readsPackageDirectory() {
        val dir = createTempDir("plugin-read")
        dir.resolve("pack.json").writeText(sample)
        dir.resolve("demo.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
        val pkg = PluginPackage.readDirectory(dir)
        assertEquals("demo", pkg.manifest.providers.single { it.id == "demo" }.id)
        assertEquals(4, pkg.wasmBytes.size)
    }

    @Test
    fun rejectsZipTraversal() {
        val zip = File.createTempFile("plugin", ".zip")
        ZipOutputStream(zip.outputStream()).use { output ->
            output.putNextEntry(ZipEntry("../escape.txt"))
            output.write("x".toByteArray())
            output.closeEntry()
        }
        val destination = createTempDir("plugin-extract")
        val failure = runCatching { PluginPackage.extractZip(zip, destination) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("越界路径"))
    }
}
