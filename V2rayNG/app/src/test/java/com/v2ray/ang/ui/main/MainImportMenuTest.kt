package com.v2ray.ang.ui.main

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MainImportMenuTest {

    @Test
    fun bulkMenuEntriesCarryTheChosenScope() {
        val scoped = MainMoreMenuAction.entries.filter { it.toBulkAction(BulkScope.AllGroups) != null }
        assertEquals(
            listOf(
                MainMoreMenuAction.DeleteAll,
                MainMoreMenuAction.DeleteDuplicate,
                MainMoreMenuAction.DeleteInvalid,
                MainMoreMenuAction.SortByTestResults,
                MainMoreMenuAction.TestAll,
                MainMoreMenuAction.TestAllRealPing,
            ),
            scoped
        )
        assertEquals(MainAction.RemoveAllServers(BulkScope.AllGroups), MainMoreMenuAction.DeleteAll.toBulkAction(BulkScope.AllGroups))
        assertEquals(MainAction.SortByTestResults(BulkScope.CurrentGroup), MainMoreMenuAction.SortByTestResults.toBulkAction(BulkScope.CurrentGroup))
    }

    @Test
    fun destructiveBulkEntriesAreTheThreeDeletes() {
        assertEquals(
            listOf(
                MainMoreMenuAction.DeleteAll,
                MainMoreMenuAction.DeleteDuplicate,
                MainMoreMenuAction.DeleteInvalid,
            ),
            MainMoreMenuAction.entries.filter { it.isDestructiveBulkAction() }
        )
    }

    @Test
    fun fixedScopeEntriesHaveNoBulkAction() {
        for (action in listOf(
            MainMoreMenuAction.RestartService,
            MainMoreMenuAction.ExportAll,
            MainMoreMenuAction.LocateSelected,
            MainMoreMenuAction.UpdateSubscriptions,
            MainMoreMenuAction.FavoriteFolders,
        )) {
            assertNull(action.toBulkAction(BulkScope.AllGroups))
        }
    }

    @Test
    fun tvMoreMenuLeavesRestartToTheToolbarAndOmitsDeleteAll() {
        assertEquals(listOf(MainMoreMenuAction.RestartService, MainMoreMenuAction.DeleteAll),
            MainMoreMenuAction.entries - tvMoreMenuActions.toSet())
    }

    @Test
    fun regularShareMenuIncludesShareAndFavoriteActions() {
        val expected = listOf(
            ServerMenuAction.ShareQRCode,
            ServerMenuAction.ShareClipboard,
            ServerMenuAction.ShareFullContent,
            ServerMenuAction.Favorite,
        )
        assertEquals(expected, serverMenuActions(isComplexProfile = false, includeManagementActions = false))
    }

    @Test
    fun regularMoreMenuContainsEveryActionInDisplayOrder() {
        assertEquals(
            ServerMenuAction.entries,
            serverMenuActions(isComplexProfile = false, includeManagementActions = true),
        )
    }

    @Test
    fun complexShareMenuKeepsFullContentAndFavorite() {
        assertEquals(
            listOf(ServerMenuAction.ShareFullContent, ServerMenuAction.Favorite),
            serverMenuActions(isComplexProfile = true, includeManagementActions = false),
        )
    }

    @Test
    fun complexMoreMenuRetainsManagementActions() {
        val expected = listOf(
            ServerMenuAction.ShareFullContent,
            ServerMenuAction.Favorite,
            ServerMenuAction.Edit,
            ServerMenuAction.Delete,
        )
        assertEquals(expected, serverMenuActions(isComplexProfile = true, includeManagementActions = true))
    }
}
