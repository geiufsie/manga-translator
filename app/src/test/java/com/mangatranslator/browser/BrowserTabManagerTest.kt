package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserTabManagerTest {

    @Test
    fun startsWithSingleNormalStartPageTab() {
        val mgr = BrowserTabManager()
        assertEquals(1, mgr.count)
        assertTrue(mgr.activeTab.isStartPage)
        assertFalse(mgr.activeTab.isIncognito)
        assertFalse(mgr.hasIncognitoTabs())
    }

    @Test
    fun openSwitchAndUpdateTabs() {
        val mgr = BrowserTabManager()
        val firstId = mgr.activeTabId

        val t2 = mgr.openTab(url = "https://example.com/ch1", title = "Ch 1", isIncognito = false)
        assertNotNull(t2)
        assertEquals(2, mgr.count)
        assertEquals(t2!!.id, mgr.activeTabId)
        assertFalse(t2.isStartPage)
        assertEquals("https://example.com/ch1", t2.url)

        // Open background incognito tab (activate = false)
        val t3 = mgr.openTab(url = "https://secret.example/", isIncognito = true, activate = false)
        assertNotNull(t3)
        assertEquals(3, mgr.count)
        assertEquals(t2.id, mgr.activeTabId)
        assertTrue(mgr.hasIncognitoTabs())
        assertTrue(mgr.isLastIncognitoTab(t3!!.id))

        // Switch & update title
        assertNotNull(mgr.switchTo(t3.id))
        mgr.updateTab(t3.id, title = "Secret Page")
        assertEquals("Secret Page", mgr.activeTab.title)

        // Non-existent switch returns null and leaves active unchanged
        assertNull(mgr.switchTo(9999))
        assertEquals(t3.id, mgr.activeTabId)

        // Back to first tab
        assertNotNull(mgr.switchTo(firstId))
        assertEquals(firstId, mgr.activeTabId)
    }

    @Test
    fun enforcesMaxTabsLimit() {
        val mgr = BrowserTabManager(maxTabs = 3)
        assertNotNull(mgr.openTab("https://a.example/"))
        assertNotNull(mgr.openTab("https://b.example/"))
        assertNull(mgr.openTab("https://c.example/"))
        assertEquals(3, mgr.count)
    }

    @Test
    fun rejectsNonHttpUrlsAsStartPage() {
        val mgr = BrowserTabManager()
        val t = mgr.openTab(url = "javascript:alert(1)")!!
        assertTrue(t.isStartPage)
        assertEquals("", t.url)
    }

    @Test
    fun closeTab_switchesToAdjacentAndReplacesLastWithFreshNormalTab() {
        val mgr = BrowserTabManager()
        val t1 = mgr.activeTab
        val t2 = mgr.openTab("https://two.example/")!!
        val t3 = mgr.openTab("https://three.example/", isIncognito = true)!!
        assertTrue(mgr.isLastIncognitoTab(t3.id))

        // Closing active last tab (t3) activates t2
        val (afterT3, closedT3) = mgr.closeTab(t3.id)
        assertEquals(t3.id, closedT3?.id)
        assertEquals(t2.id, afterT3.id)
        assertFalse(mgr.hasIncognitoTabs())

        // Closing inactive tab (t1) keeps t2 active
        val (afterT1, closedT1) = mgr.closeTab(t1.id)
        assertEquals(t1.id, closedT1?.id)
        assertEquals(t2.id, afterT1.id)

        // Closing the final remaining tab replaces it with a fresh normal Start Page tab
        val (afterLast, closedLast) = mgr.closeTab(t2.id)
        assertEquals(t2.id, closedLast?.id)
        assertEquals(1, mgr.count)
        assertNotEquals(t2.id, afterLast.id)
        assertTrue(afterLast.isStartPage)
        assertFalse(afterLast.isIncognito)

        // Closing missing tab is a no-op
        val (unchanged, nothing) = mgr.closeTab(123456)
        assertNull(nothing)
        assertEquals(afterLast.id, unchanged.id)
    }

    @Test
    fun closeAllTabs_returnsAllAndCreatesSingleFreshStartTab() {
        val mgr = BrowserTabManager()
        mgr.openTab("https://a.example/")
        mgr.openTab("https://b.example/", isIncognito = true)
        val closed = mgr.closeAllTabs()
        assertEquals(3, closed.size)
        assertEquals(1, mgr.count)
        assertTrue(mgr.activeTab.isStartPage)
        assertFalse(mgr.activeTab.isIncognito)
        assertFalse(mgr.hasIncognitoTabs())
    }

    @Test
    fun tabGroups_createMoveRenameRecolorUngroupAndGridFiltering() {
        val mgr = BrowserTabManager()
        val t1 = mgr.activeTab
        val t2 = mgr.openTab("https://manga.example/1", title = "One Piece")!!
        val t3 = mgr.openTab("https://manga.example/2", title = "Naruto")!!
        val tInc = mgr.openTab("https://secret.example/", title = "Private", isIncognito = true)!!

        val grp = mgr.createGroup("Đang đọc", BrowserTabGroup.PALETTE[0], isIncognito = false, initialTabIds = listOf(t2.id, t3.id))
        assertEquals(2, mgr.getTabsInGroup(grp.id).size)

        // Cannot move incognito tab into normal group
        assertFalse(mgr.moveTabToGroup(tInc.id, grp.id))

        // Normal grid shows [SingleTab(t1), GroupCard(grp, [t2, t3])]
        val normalGrid = mgr.buildGridEntries(isIncognito = false)
        assertEquals(2, normalGrid.size)
        assertTrue(normalGrid[0] is TabGridEntry.SingleTab)
        assertTrue(normalGrid[1] is TabGridEntry.GroupCard)

        // Search filter matches group name or member tab title
        assertEquals(1, mgr.buildGridEntries(isIncognito = false, query = "naruto").size)
        assertEquals(1, mgr.buildGridEntries(isIncognito = false, query = "đang đọc").size)
        assertEquals(0, mgr.buildGridEntries(isIncognito = false, query = "nonexistent").size)
        assertEquals(1, mgr.buildGridEntries(isIncognito = false, groupsOnly = true).size)

        // Rename & recolor
        mgr.renameGroup(grp.id, "Manga")
        mgr.recolorGroup(grp.id, BrowserTabGroup.PALETTE[1])
        assertEquals("Manga", mgr.getGroup(grp.id)?.name)
        assertEquals(BrowserTabGroup.PALETTE[1], mgr.getGroup(grp.id)?.colorArgb)

        // Close single tab with Undo -> restores tab AND its pruned group
        val (_, rec) = mgr.closeTabWithRecord(t2.id)
        assertNotNull(rec)
        assertEquals(1, mgr.getTabsInGroup(grp.id).size)
        val restored = mgr.restoreClosedTab(rec!!)
        assertEquals(t2.id, restored?.id)
        assertEquals(2, mgr.getTabsInGroup(grp.id).size)

        // Ungroup leaves all tabs intact
        mgr.ungroup(grp.id)
        assertNull(mgr.getGroup(grp.id))
        assertEquals(3, mgr.normalCount)
        assertEquals(t1.id, mgr.buildGridEntries(isIncognito = false).let { (it[0] as TabGridEntry.SingleTab).tab.id })

        // Close group removes all members at once
        val grp2 = mgr.createGroup("Temp", initialTabIds = listOf(t2.id, t3.id))
        val (_, closedMembers) = mgr.closeGroup(grp2.id)
        assertEquals(2, closedMembers.size)
        assertEquals(1, mgr.normalCount)
    }
}
