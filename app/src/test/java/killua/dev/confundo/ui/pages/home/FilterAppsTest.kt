package killua.dev.confundo.ui.pages.home

import org.junit.Assert.assertEquals
import org.junit.Test

class FilterAppsTest {
    private val a = AppListItem("pkg.one", "apple", false, false)
    private val b = AppListItem("pkg.two", "Beta", true, true)
    private val c = AppListItem("pkg.three", "Cat", false, true)
    private val apps = listOf(c, a, b)

    @Test fun keepsCaseInsensitiveNameOrderAndEnabledPriority() {
        val filter = FilterApps("")
        assertEquals(listOf(a, b, c), filter(apps).visibleApps)
        assertEquals(listOf(c, b, a), filter.copy(sort = AppSortOrder.NameDesc)(apps).visibleApps)
        assertEquals(listOf(b, c, a), filter.copy(sort = AppSortOrder.EnabledFirst)(apps).visibleApps)
    }

    @Test fun combinesStatusScopeAndSearchWithoutChangingBatchSource() {
        val filter = FilterApps(" PKG. ", showSystemApps = false, status = AppStatusFilter.Enabled)
        assertEquals(listOf(c), filter(apps).visibleApps)
        assertEquals(apps, filter(apps).apps)
        assertEquals(listOf(a), filter.copy(status = AppStatusFilter.Disabled)(apps).visibleApps)
        assertEquals(listOf(b), filter.copy(searchQuery = "beT", showSystemApps = true)(apps).visibleApps)
    }
}
