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
    fun iconCatalogHas63DeduplicatedLumiVectorIconsSyncedWithDesktop() {
        val all = dev.nonlog.geminicompanion.model.ProjectIconCatalog.ALL
        assertEquals(63, all.size)
        val keys = all.map { it.key }.toSet()
        val pathSets = all.map { it.paths.joinToString("|") }.toSet()
        assertEquals(63, keys.size)
        assertEquals(63, pathSets.size)

        for (spec in all) {
            var moveCount = 0
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            val sink = object : dev.nonlog.geminicompanion.model.SvgPathSink {
                private fun track(x: Float, y: Float) {
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                }
                override fun moveTo(x: Float, y: Float) { moveCount++; track(x, y) }
                override fun lineTo(x: Float, y: Float) = track(x, y)
                override fun quadTo(x1: Float, y1: Float, x2: Float, y2: Float) = track(x2, y2)
                override fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = track(x3, y3)
                override fun close() {}
            }
            for (d in spec.paths) {
                dev.nonlog.geminicompanion.model.SvgPathRenderer.emitPath(d, sink)
            }
            org.junit.Assert.assertTrue("Icon ${spec.key} must emit path moves", moveCount > 0)
            org.junit.Assert.assertTrue("Icon ${spec.key} bounds valid ($minX..$maxX, $minY..$maxY)", minX >= -20f && minY >= -20f && maxX <= 980f && maxY <= 980f)
        }

        assertEquals("android", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("android"))
        assertEquals("windows", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("windows"))
        assertEquals("terminal", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("terminal"))
        assertEquals("server", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("vps"))
        assertEquals("gateway", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("newapi"))
        assertEquals("serverless", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("cloudflare"))
        assertEquals("deploy", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("vercel"))
        assertEquals("memory", dev.nonlog.geminicompanion.model.ProjectIconCatalog.normalizeKey("memory"))
    }

    @Test
    fun deleteProjectRecordsTombstonesAndPreventsResurrectionOnSyncMerge() {
        val (s1, pOld) = ProjectStoreState().createProject("Windows 端通用管理", "#4c8df6", icon = "windows")
        val (s2, pNew) = s1.createProject("Windows", "#4c8df6", icon = "windows")
        assertNotNull(pOld)
        assertNotNull(pNew)

        // Delete old Chinese project locally
        val localAfterDelete = s2.deleteProject(pOld!!.id, nowMs = pOld.updatedAt + 5_000L)
        assertEquals(listOf("Windows"), localAfterDelete.projects.map { it.name })

        // Merging stale remote (which still has the old Chinese project) must NOT resurrect it
        val mergedAfterLocalDelete = localAfterDelete.mergeFrom(s2)
        assertEquals(listOf("Windows"), mergedAfterLocalDelete.projects.map { it.name })

        // Round-trip through JSON & propagate deletion to a stale client that still had old project
        val syncedJson = mergedAfterLocalDelete.toJsonString()
        val remoteWithTombstone = ProjectStoreState.fromJsonString(syncedJson)
        val staleClientMerged = s2.mergeFrom(remoteWithTombstone)
        assertEquals(listOf("Windows"), staleClientMerged.projects.map { it.name })
    }

    @Test
    fun mergeFromDeduplicatesMovedChatsAcrossFoldersAndPreservesPrefixedTombstones() {
        // Tear Bug #1: chat moved from General -> Android on phone must not exist in both after merge
        val (base1, gen) = ProjectStoreState().createProject("General")
        val (base2, andr) = base1.createProject("Android")
        val webState = base2.assignChat(gen!!.id, "c1", "Chat 1", nowMs = 1_000L)
        val phoneState = webState.assignChat(andr!!.id, "c1", "Chat 1", nowMs = 2_000L)

        val mergedOnWeb = webState.mergeFrom(phoneState)
        val mergedOnPhone = phoneState.mergeFrom(webState)
        assertEquals("Android", mergedOnWeb.findProjectForChat("c1")?.name)
        assertEquals(0, mergedOnWeb.projects.first { it.name == "General" }.items.size)
        assertEquals(1, mergedOnWeb.projects.first { it.name == "Android" }.items.size)
        assertEquals("Android", mergedOnPhone.findProjectForChat("c1")?.name)
        assertEquals(0, mergedOnPhone.projects.first { it.name == "General" }.items.size)

        // Tear Bug #2: removedChats JSON with c_ prefix must preserve tombstone timestamp
        val rawWithPrefix = """{"version":1,"projects":[],"removedChats":{"c_c1":5000}}"""
        val parsed = ProjectStoreState.fromJsonString(rawWithPrefix)
        assertEquals(5000L, parsed.removedChats["c1"])
        val afterRemovalMerge = mergedOnWeb.mergeFrom(parsed)
        assertNull(afterRemovalMerge.findProjectForChat("c1"))
    }
}
