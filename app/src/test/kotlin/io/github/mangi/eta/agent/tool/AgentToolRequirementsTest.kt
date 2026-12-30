package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.imagegen.ImageGenToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolRequirementsTest {
    @Test
    fun everyRegisteredToolHasExactlyOneRequirement() {
        val tools = catalog(root = true)
            .also { CharacterMemoryTools.appendSchemas(it) }
            .also { ImageGenToolCatalog.appendTo(it) }
        val executionOnly = setOf("input_text", "replace_text", "clear_text", "paste_text") +
            AgentConsolidatedTools.legacyToolNames
        assertEquals(AgentToolRequirements.toolNames - executionOnly, tools.names())
        executionOnly.forEach { name -> assertFalse("$name 仅保留执行兼容，不再向模型暴露", name in tools.names()) }
        assertEquals(tools.length(), tools.names().size)
        assertFalse(tools.toString().contains("rootRequirement"))
    }

    @Test
    fun ordinaryCatalogDoesNotExposeCharacterMemoryTools() {
        assertTrue(catalog(root = true).names().none { it in CharacterMemoryTools.NAMES })
        assertTrue(catalog(root = true).names().none { it in ImageGenToolCatalog.names })
    }

    @Test
    fun unknownToolCannotEnterTheModelCatalog() {
        val unknown = JSONArray().put(JSONObject().put("function", JSONObject().put("name", "new_tool")))
        assertThrows(IllegalArgumentException::class.java) {
            AgentToolRequirements.project(unknown, rootAvailable = true)
        }
    }

    @Test
    fun rootlessProjectionRemovesPrivilegedToolsAndNarrowsMixedSchemasWithoutMutatingSource() {
        val original = catalog(root = true)
        val projected = AgentToolRequirements.project(original, rootAvailable = false)
        val required = AgentToolRequirements.toolNames.filter {
            AgentToolRequirements.rootRequirement(it) == RootRequirement.REQUIRED
        }
        assertTrue(required.isNotEmpty())
        assertTrue(required.none { it in projected.names() })
        assertTrue(setOf("terminal", "terminal_job", "terminal_daemon", "read_file", "read_image", "show_image", "observe_screen", "browser_use").all {
            it in projected.names()
        })
        assertEquals("[\"user\"]", projected.properties("terminal").getJSONObject("identity").getJSONArray("enum").toString())
        assertEquals(2, original.properties("terminal").getJSONObject("identity").getJSONArray("enum").length())
        assertFalse(projected.properties("press_key").getJSONObject("button").getJSONArray("enum").toString().contains("PASTE"))
        assertFalse(projected.toString().contains("/data/local/tmp/eta"))
        assertFalse(projected.properties("read_image").getJSONObject("path").toString().contains("Root"))
        assertFalse(projected.properties("show_image").getJSONObject("path").toString().contains("Root"))
    }

    @Test
    fun ordinaryAuthorizationIsIndependentFromRootAndForegroundIntentsDoNotNeedAccessibility() {
        val restricted = AgentToolCapabilities(
            rootAvailable = false, accessibilityAvailable = false,
            notificationsAllowed = false, usageAllowed = false, locationAllowed = false, colorOs = false,
        )
        val names = restricted.project(catalog(root = true)).names()
        assertTrue(setOf("launch_app", "open_uri", "terminal", "browser_use", "device_info", "device_control", "alarm", "personal_activity").all { it in names })
        assertTrue(setOf("observe_screen", "wait_for_text", "wait_for_package", "personal_search", "note", "read_credentials").none { it in names })
        assertEquals("ROOT_REQUIRED", restricted.unavailableCode("search_coloros_notes"))
        assertEquals("DEVICE_UNSUPPORTED", restricted.copy(rootAvailable = true).unavailableCode("search_coloros_notes"))
        assertEquals(null, restricted.copy(notificationsAllowed = true).unavailableCode("recent_notifications"))
        assertEquals("NOTIFICATION_ACCESS_REQUIRED", restricted.copy(rootAvailable = true).unavailableCode("search_personal_orders"))
        assertEquals(null, restricted.copy(rootAvailable = true, colorOs = true).unavailableCode("search_personal_orders"))
        assertEquals(null, restricted.copy(accessibilityAvailable = true).unavailableCode("observe_screen"))
        assertEquals(null, restricted.copy(accessibilityRecoveryAvailable = true).unavailableCode("observe_screen"))
    }

    @Test
    @Test
    fun rootWithoutAccessibilityStillExposesGuiTools() {
        // Root 已授权但无障碍未开启：特权 shell 兜底，GUI 工具仍暴露且投影通过。
        val rootOnly = AgentToolCapabilities(rootAvailable = true, accessibilityAvailable = false)
        assertEquals(null, rootOnly.unavailableCode("observe_screen"))
        assertTrue(setOf("observe_screen", "tap", "type_text", "press_key").all {
            it in rootOnly.project(catalog(root = true)).names()
        })
        // 两者皆无时维持拒绝。
        val noPrivilege = AgentToolCapabilities(rootAvailable = false, accessibilityAvailable = false)
        assertEquals("ACCESSIBILITY_UNAVAILABLE", noPrivilege.unavailableCode("observe_screen"))
    }

    @Test
    fun shellToolsNeedPrivilegedShellButNotRealRoot() {
        // get_logcat / set_setting 等已归为 SHELL：特权 shell（root 或 Shizuku）即可。
        assertTrue(AgentToolRequirements.rootDenied("get_logcat", JSONObject(), false, false))
        assertFalse(AgentToolRequirements.rootDenied("get_logcat", JSONObject(), false, true))
        assertFalse(AgentToolRequirements.rootDenied("set_setting", JSONObject(), false, true))
        // 真 root 专属工具即便有 Shizuku 也不能放行。
        assertTrue(AgentToolRequirements.rootDenied("search_messages", JSONObject(), false, true))
        assertFalse(AgentToolRequirements.rootDenied("search_messages", JSONObject(), true, true))
        val projected = AgentToolRequirements.project(catalog(root = true), rootAvailable = true)
        assertTrue("get_logcat" in projected.names())
        assertTrue("set_setting" in projected.names())
        assertTrue("search_messages" in projected.names())
    }

    @Test
    fun rootOnlyToolsAndPrivilegedKeysAreDeniedWithoutRoot() {
        assertTrue(AgentToolRequirements.rootDenied("press_key", JSONObject().put("button", "PASTE"), false))
        assertTrue(AgentToolRequirements.rootDenied("set_setting", JSONObject(), false))
        assertFalse(AgentToolRequirements.rootDenied("set_setting", JSONObject(), true))
    }

    @Test
    fun pasteIsAllowedWhenPrivilegedShellAvailable() {
        // 无障碍缺席时 PASTE 走 shell input keyevent 279，root 或 Shizuku 任一可用即放行。
        assertFalse(AgentToolRequirements.rootDenied(
            "press_key", JSONObject().put("button", "PASTE"), false, true,
        ))
        assertFalse(AgentToolRequirements.rootDenied(
            "press_key", JSONObject().put("button", "PASTE"), true, true,
        ))
        assertTrue(AgentToolRequirements.rootDenied(
            "press_key", JSONObject().put("button", "PASTE"), false, false,
        ))
        // 非 PASTE 按键不受影响。
        assertFalse(AgentToolRequirements.rootDenied(
            "press_key", JSONObject().put("button", "BACK"), false, false,
        ))
    }

    @Test
    fun frameworkConnectionDoesNotGrantRootAndRootSnapshotDoesNotRequireFramework() {
        assertEquals(LsposedRequirement.OPTIONAL, AgentToolRequirements.find("search_coloros_memories")?.lsposedRequirement)
        assertEquals("ROOT_REQUIRED", AgentToolCapabilities(rootAvailable = false, lsposedAvailable = true)
            .unavailableCode("search_coloros_memories"))
        assertEquals(null, AgentToolCapabilities(rootAvailable = true, lsposedAvailable = false)
            .unavailableCode("search_coloros_memories"))
    }

    @Test
    fun indexedSearchNeedsRootAndColorOsButDoesNotRequireAnXposedConnection() {
        assertEquals("ROOT_REQUIRED", AgentToolCapabilities(rootAvailable = false, colorOs = true)
            .unavailableCode("search_bills"))
        assertEquals("DEVICE_UNSUPPORTED", AgentToolCapabilities(rootAvailable = true, colorOs = false)
            .unavailableCode("search_bills"))
        assertEquals(null, AgentToolCapabilities(rootAvailable = true, colorOs = true, lsposedAvailable = false)
            .unavailableCode("search_bills"))
    }

    @Test
    fun nonColorOsNarrowsPersonalSearchMatchEnumToNameOnly() {
        val nonColorOsCatalog = AgentToolCatalog.build(
            terminalTools = true, browserTools = true, deviceDirectTools = true,
            deviceSensitiveReadTools = true, deviceSensitiveActionTools = true,
            skillGitHubDiscovery = true, skillGitHubInstall = true, memoryTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, colorOs = false),
        )
        val matchEnum = nonColorOsCatalog.properties("personal_search")
            .getJSONObject("match")
            .getJSONArray("enum")
        assertEquals(listOf("name"), (0 until matchEnum.length()).map { matchEnum.getString(it) })
        val colorOsMatchEnum = catalog(root = true).properties("personal_search")
            .getJSONObject("match")
            .getJSONArray("enum")
        assertEquals(listOf("name", "content"), (0 until colorOsMatchEnum.length()).map { colorOsMatchEnum.getString(it) })
    }

    private fun catalog(root: Boolean) = AgentToolCatalog.build(
        terminalTools = true, browserTools = true, deviceDirectTools = true,
        deviceSensitiveReadTools = true, deviceSensitiveActionTools = true,
        skillGitHubDiscovery = true, skillGitHubInstall = true, memoryTools = true,
        capabilities = AgentToolCapabilities(rootAvailable = root),
    )

    private fun JSONArray.names(): Set<String> = (0 until length()).mapTo(linkedSetOf()) {
        getJSONObject(it).getJSONObject("function").getString("name")
    }

    private fun JSONArray.properties(name: String): JSONObject = (0 until length())
        .map { getJSONObject(it).getJSONObject("function") }
        .single { it.getString("name") == name }.getJSONObject("parameters").getJSONObject("properties")
}
