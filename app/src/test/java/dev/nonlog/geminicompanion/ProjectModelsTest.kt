package dev.nonlog.geminicompanion

import dev.nonlog.geminicompanion.model.ProjectStoreState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectModelsTest {

    @Test
    fun webUserscriptJsonRoundTripAndMoveSemantics() {
        // Exact JSON schema exported by desktop gemini-usage-timeline.user.js v1.4.1
        val webJson = """
            {
              "version": 1,
              "sectionCollapsed": false,
              "projects": [
                {
                  "id": "proj_abc",
                  "name": "Conduit",
                  "color": "#4c8df6",
                  "collapsed": false,
                  "items": [
                    {
                      "convId": "c919fcece40da601",
                      "href": "/app/c919fcece40da601",
                      "title": "Conduit 项目阶段四修复",
                      "addedAt": 1796200000000
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        var state = ProjectStoreState.fromJsonString(webJson)
        assertEquals(1, state.projects.size)
        assertEquals("Conduit", state.projects[0].name)
        assertEquals("proj_abc", state.findProjectForChat(convId = "c_c919fcece40da601")?.id)

        val (withVps, vps) = state.createProject("VPS", "#34a853", iconId = 12)
        assertNotNull(vps)
        assertEquals(12, vps!!.iconId)
        state = withVps.assignChat(vps.id, "c919fcece40da601", "Conduit 项目阶段四修复")
        assertEquals(vps.id, state.findProjectForChat(convId = "c919fcece40da601")?.id)
        assertEquals(0, state.projects.first { it.id == "proj_abc" }.items.size)

        val exported = state.toJsonString()
        val reimported = ProjectStoreState.fromJsonString(exported)
        assertEquals(2, reimported.projects.size)
        assertEquals(12, reimported.projects.first { it.name == "VPS" }.iconId)
        assertEquals("VPS", reimported.findProjectForChat(title = "Conduit 项目阶段四修复")?.name)

        val removed = reimported.removeChat(convId = "c919fcece40da601")
        assertNull(removed.findProjectForChat(convId = "c919fcece40da601"))
    }

    @Test
    fun iconCatalogHas42LumiIconsSyncedWithDesktop() {
        val all = dev.nonlog.geminicompanion.model.ProjectIconCatalog.ALL
        assertEquals(42, all.size)
        assertEquals("desktop", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("desktop"))
        assertEquals("server", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("server"))
        assertEquals("agent", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("agent"))
    }
}
