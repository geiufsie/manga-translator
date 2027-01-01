package com.mangatranslator.browser

/**
 * Immutable metadata snapshot for a single browser tab.
 * Kept free of Android framework types so tab lifecycle and grouping logic are unit-testable on the JVM.
 */
data class BrowserTabInfo(
    val id: Int,
    val title: String = "",
    val url: String = "",
    val isIncognito: Boolean = false,
    val isStartPage: Boolean = true,
    val groupId: Int? = null
)

/** Immutable metadata for a Chrome-style tab group. */
data class BrowserTabGroup(
    val id: Int,
    val name: String = "",
    val colorArgb: Int = DEFAULT_COLOR,
    val isIncognito: Boolean = false
) {
    companion object {
        const val DEFAULT_COLOR = 0xFF56B870.toInt() // calm Chrome-inspired green
        val PALETTE = intArrayOf(
            0xFF56B870.toInt(), // Green
            0xFF60A5FA.toInt(), // Blue
            0xFFA78BFA.toInt(), // Violet
            0xFFFBBF24.toInt(), // Amber
            0xFFF87171.toInt(), // Coral
            0xFF2DD4BF.toInt(), // Teal
            0xFFA1A1AA.toInt()  // Neutral Gray
        )
    }
}

sealed class TabGridEntry {
    data class SingleTab(val tab: BrowserTabInfo) : TabGridEntry()
    data class GroupCard(val group: BrowserTabGroup, val members: List<BrowserTabInfo>) : TabGridEntry()
}

data class ClosedTabRecord(
    val tab: BrowserTabInfo,
    val index: Int,
    val groupSnapshot: BrowserTabGroup?
)

/**
 * In-memory multi-tab and tab-group state manager for [BrowserActivity].
 * Guarantees there is always at least one active tab and bounds open tabs to [maxTabs].
 */
class BrowserTabManager(val maxTabs: Int = DEFAULT_MAX_TABS) {

    companion object {
        const val DEFAULT_MAX_TABS = 24
    }

    private val _tabs = ArrayList<BrowserTabInfo>()
    private val _groups = ArrayList<BrowserTabGroup>()
    private var nextId = 1
    private var nextGroupId = 1

    var activeTabId: Int = -1
        private set

    init {
        val initial = BrowserTabInfo(id = nextId++, isIncognito = false, isStartPage = true)
        _tabs.add(initial)
        activeTabId = initial.id
    }

    val tabs: List<BrowserTabInfo>
        get() = _tabs.toList()

    val groups: List<BrowserTabGroup>
        get() = _groups.toList()

    val count: Int
        get() = _tabs.size

    val normalCount: Int
        get() = _tabs.count { !it.isIncognito }

    val incognitoCount: Int
        get() = _tabs.count { it.isIncognito }

    val activeTab: BrowserTabInfo
        get() = _tabs.firstOrNull { it.id == activeTabId } ?: _tabs.first()

    fun getTab(tabId: Int): BrowserTabInfo? = _tabs.firstOrNull { it.id == tabId }

    fun getGroup(groupId: Int): BrowserTabGroup? = _groups.firstOrNull { it.id == groupId }

    fun getGroups(isIncognito: Boolean): List<BrowserTabGroup> =
        _groups.filter { it.isIncognito == isIncognito }

    fun getTabsInGroup(groupId: Int): List<BrowserTabInfo> =
        _tabs.filter { it.groupId == groupId }

    fun hasIncognitoTabs(): Boolean = _tabs.any { it.isIncognito }

    fun isLastIncognitoTab(tabId: Int): Boolean {
        val tab = getTab(tabId) ?: return false
        return tab.isIncognito && _tabs.count { it.isIncognito } == 1
    }

    /**
     * Opens a new tab (optionally placed directly inside [groupId]).
     * Returns `null` if [maxTabs] has already been reached.
     */
    fun openTab(
        url: String? = null,
        title: String = "",
        isIncognito: Boolean = false,
        activate: Boolean = true,
        groupId: Int? = null
    ): BrowserTabInfo? {
        if (_tabs.size >= maxTabs) return null
        val cleanUrl = url?.trim().orEmpty()
        val hasHttpUrl = cleanUrl.startsWith("http://", ignoreCase = true) ||
            cleanUrl.startsWith("https://", ignoreCase = true)
        val validGroupId = groupId?.takeIf { gid ->
            _groups.any { it.id == gid && it.isIncognito == isIncognito }
        }
        val tab = BrowserTabInfo(
            id = nextId++,
            title = title.trim(),
            url = if (hasHttpUrl) cleanUrl else "",
            isIncognito = isIncognito,
            isStartPage = !hasHttpUrl,
            groupId = validGroupId
        )
        _tabs.add(tab)
        if (activate) {
            activeTabId = tab.id
        }
        return tab
    }

    /** Switches active tab to [tabId]. Returns the newly active tab or `null` if missing. */
    fun switchTo(tabId: Int): BrowserTabInfo? {
        val target = _tabs.firstOrNull { it.id == tabId } ?: return null
        activeTabId = target.id
        return target
    }

    /** Updates metadata for an existing tab without reordering tabs. */
    fun updateTab(
        tabId: Int,
        url: String? = null,
        title: String? = null,
        isStartPage: Boolean? = null
    ): BrowserTabInfo? {
        val idx = _tabs.indexOfFirst { it.id == tabId }
        if (idx < 0) return null
        val cur = _tabs[idx]
        val updated = cur.copy(
            url = url ?: cur.url,
            title = title ?: cur.title,
            isStartPage = isStartPage ?: cur.isStartPage
        )
        _tabs[idx] = updated
        return updated
    }

    /** Creates a new tab group and optionally assigns matching-mode tabs to it. */
    fun createGroup(
        name: String = "",
        colorArgb: Int = BrowserTabGroup.PALETTE[_groups.size % BrowserTabGroup.PALETTE.size],
        isIncognito: Boolean = false,
        initialTabIds: List<Int> = emptyList()
    ): BrowserTabGroup {
        val group = BrowserTabGroup(
            id = nextGroupId++,
            name = name.trim(),
            colorArgb = colorArgb,
            isIncognito = isIncognito
        )
        _groups.add(group)
        for (tid in initialTabIds) {
            val idx = _tabs.indexOfFirst { it.id == tid && it.isIncognito == isIncognito }
            if (idx >= 0) {
                _tabs[idx] = _tabs[idx].copy(groupId = group.id)
            }
        }
        return group
    }

    fun renameGroup(groupId: Int, name: String): BrowserTabGroup? {
        val idx = _groups.indexOfFirst { it.id == groupId }
        if (idx < 0) return null
        val updated = _groups[idx].copy(name = name.trim())
        _groups[idx] = updated
        return updated
    }

    fun recolorGroup(groupId: Int, colorArgb: Int): BrowserTabGroup? {
        val idx = _groups.indexOfFirst { it.id == groupId }
        if (idx < 0) return null
        val updated = _groups[idx].copy(colorArgb = colorArgb)
        _groups[idx] = updated
        return updated
    }

    /** Moves [tabId] into [groupId] (or ungroups when `groupId == null`). Prunes empty groups. */
    fun moveTabToGroup(tabId: Int, groupId: Int?): Boolean {
        val idx = _tabs.indexOfFirst { it.id == tabId }
        if (idx < 0) return false
        val tab = _tabs[idx]
        if (groupId != null) {
            val grp = getGroup(groupId) ?: return false
            if (grp.isIncognito != tab.isIncognito) return false
        }
        _tabs[idx] = tab.copy(groupId = groupId)
        pruneEmptyGroups()
        return true
    }

    /** Detaches all tabs from [groupId] and deletes the group container. */
    fun ungroup(groupId: Int) {
        for (i in _tabs.indices) {
            if (_tabs[i].groupId == groupId) {
                _tabs[i] = _tabs[i].copy(groupId = null)
            }
        }
        _groups.removeAll { it.id == groupId }
    }

    /** Closes all tabs in [groupId] and deletes the group. Returns `(newActiveTab, closedTabs)`. */
    fun closeGroup(groupId: Int): Pair<BrowserTabInfo, List<BrowserTabInfo>> {
        val closed = _tabs.filter { it.groupId == groupId }
        if (closed.isEmpty()) {
            _groups.removeAll { it.id == groupId }
            return activeTab to emptyList()
        }
        val firstIdx = _tabs.indexOfFirst { it.groupId == groupId }
        val activeWasClosed = closed.any { it.id == activeTabId }
        _tabs.removeAll { it.groupId == groupId }
        _groups.removeAll { it.id == groupId }
        if (_tabs.isEmpty()) {
            val fresh = BrowserTabInfo(id = nextId++, isIncognito = false, isStartPage = true)
            _tabs.add(fresh)
            activeTabId = fresh.id
            return fresh to closed
        }
        if (activeWasClosed) {
            activeTabId = _tabs[firstIdx.coerceAtMost(_tabs.lastIndex)].id
        }
        return activeTab to closed
    }

    /** Closes [tabId] and returns `(newActiveTab, closedTab)`. */
    fun closeTab(tabId: Int): Pair<BrowserTabInfo, BrowserTabInfo?> =
        closeTabWithRecord(tabId).let { (next, rec) -> next to rec?.tab }

    /** Closes [tabId] and captures a [ClosedTabRecord] so the user can Undo immediately. */
    fun closeTabWithRecord(tabId: Int): Pair<BrowserTabInfo, ClosedTabRecord?> {
        val idx = _tabs.indexOfFirst { it.id == tabId }
        if (idx < 0) return activeTab to null
        val removed = _tabs.removeAt(idx)
        val grpSnap = removed.groupId?.let { getGroup(it) }
        pruneEmptyGroups()
        val record = ClosedTabRecord(removed, idx, grpSnap)
        if (_tabs.isEmpty()) {
            val fresh = BrowserTabInfo(id = nextId++, isIncognito = false, isStartPage = true)
            _tabs.add(fresh)
            activeTabId = fresh.id
            return fresh to record
        }
        if (activeTabId == tabId) {
            val nextIdx = idx.coerceAtMost(_tabs.lastIndex)
            activeTabId = _tabs[nextIdx].id
        }
        return activeTab to record
    }

    /** Restores a previously closed tab (and its group if the group was pruned). */
    fun restoreClosedTab(record: ClosedTabRecord): BrowserTabInfo? {
        if (_tabs.size >= maxTabs) return null
        if (_tabs.any { it.id == record.tab.id }) return getTab(record.tab.id)
        val grp = record.groupSnapshot
        if (grp != null && _groups.none { it.id == grp.id }) {
            _groups.add(grp)
        }
        val safeIdx = record.index.coerceIn(0, _tabs.size)
        _tabs.add(safeIdx, record.tab)
        activeTabId = record.tab.id
        return record.tab
    }

    /**
     * Closes all open tabs (optionally filtered by [isIncognitoOnly]) and ensures at least one tab remains.
     */
    fun closeAllTabs(isIncognitoOnly: Boolean? = null): List<BrowserTabInfo> {
        val closed = if (isIncognitoOnly == null) {
            val all = _tabs.toList()
            _tabs.clear()
            _groups.clear()
            all
        } else {
            val matched = _tabs.filter { it.isIncognito == isIncognitoOnly }
            _tabs.removeAll { it.isIncognito == isIncognitoOnly }
            _groups.removeAll { it.isIncognito == isIncognitoOnly }
            matched
        }
        if (_tabs.isEmpty()) {
            val fresh = BrowserTabInfo(id = nextId++, isIncognito = false, isStartPage = true)
            _tabs.add(fresh)
            activeTabId = fresh.id
        } else if (_tabs.none { it.id == activeTabId }) {
            activeTabId = _tabs.first().id
        }
        return closed
    }

    /**
     * Builds the 2-column grid entries for the Chrome-style tab manager.
     * Groups appear in-place at the position of their first member tab.
     */
    fun buildGridEntries(
        isIncognito: Boolean,
        query: String = "",
        groupsOnly: Boolean = false
    ): List<TabGridEntry> {
        val q = query.trim().lowercase()
        val modeTabs = _tabs.filter { it.isIncognito == isIncognito }
        val entries = ArrayList<TabGridEntry>()
        val emittedGroups = HashSet<Int>()

        fun tabMatches(t: BrowserTabInfo): Boolean {
            if (q.isEmpty()) return true
            return t.title.lowercase().contains(q) || t.url.lowercase().contains(q)
        }

        for (t in modeTabs) {
            val gid = t.groupId
            if (gid != null) {
                if (!emittedGroups.add(gid)) continue
                val grp = getGroup(gid) ?: continue
                val members = modeTabs.filter { it.groupId == gid }
                val groupMatches = q.isEmpty() ||
                    grp.name.lowercase().contains(q) ||
                    members.any { tabMatches(it) }
                if (groupMatches && members.isNotEmpty()) {
                    entries.add(TabGridEntry.GroupCard(grp, members))
                }
            } else if (!groupsOnly && tabMatches(t)) {
                entries.add(TabGridEntry.SingleTab(t))
            }
        }
        return entries
    }

    private fun pruneEmptyGroups() {
        val activeGroupIds = _tabs.mapNotNull { it.groupId }.toHashSet()
        _groups.removeAll { it.id !in activeGroupIds }
    }
}
