package com.v2ray.ang.ui.main

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BulkScopeTest {

    private fun profile(type: EConfigType = EConfigType.VLESS, server: String = "example.com") =
        ProfileItem(configType = type, server = server, serverPort = "443")

    @Test
    fun allGroupsCoversEverySubscriptionPlusLocalProfiles() {
        val groups = listOf(
            GroupMapItem(id = "sub-a", remarks = "A"),
            GroupMapItem(id = "", remarks = "All"),
            GroupMapItem(id = favoriteGroupId("folder-1"), remarks = "Favorites"),
            GroupMapItem(id = "sub-b", remarks = "B"),
            GroupMapItem(id = "sub-a", remarks = "A duplicated"),
        )

        assertEquals(
            listOf("sub-a", "sub-b", AppConfig.DEFAULT_SUBSCRIPTION_ID),
            storageGroupIdsForBulkAction(groups)
        )
    }

    @Test
    fun allGroupsStillReachesLocalProfilesWithoutAnyTab() {
        // The "All" tab is optional; a library with only local profiles has no tabs at all.
        assertEquals(
            listOf(AppConfig.DEFAULT_SUBSCRIPTION_ID),
            storageGroupIdsForBulkAction(emptyList())
        )
    }

    @Test
    fun duplicateScanCollapsesTheSameConnectionAcrossSubscriptions() {
        val first = ServersCache("a", profile(server = "one.example").copy(subscriptionId = "sub-a"))
        val sameConnection = ServersCache("b", profile(server = "one.example").copy(subscriptionId = "sub-b"))
        val other = ServersCache("c", profile(server = "two.example"))
        val policyGroup = ServersCache("d", profile(EConfigType.POLICYGROUP, "one.example"))
        val secondPolicyGroup = ServersCache("e", profile(EConfigType.POLICYGROUP, "one.example"))

        assertEquals(
            listOf("b"),
            duplicateServerGuids(listOf(first, sameConnection, other, policyGroup, secondPolicyGroup))
        )
    }

    @Test
    fun duplicateScanKeepsTheFirstCopyInTheFirstScannedGroup() {
        val duplicates = duplicateServerGuids(
            listOf(
                ServersCache("keep-here", profile(server = "shared.example")),
                ServersCache("drop-here", profile(server = "shared.example")),
                ServersCache("drop-again", profile(server = "shared.example")),
            )
        )

        assertEquals(listOf("drop-here", "drop-again"), duplicates)
    }

    @Test
    fun allGroupsTestListDeduplicatesProfilesSharedByTwoGroups() {
        assertEquals(
            listOf("a", "b", "c"),
            allGroupsTestGuids(listOf(listOf("a", "b"), emptyList(), listOf("b", "c")))
        )
    }

    @Test
    fun scopePickerOffersTheCurrentGroupOnlyWhenItHasProfiles() {
        val both = bulkScopeActions(
            counts = BulkScopeCounts(currentGroup = 3, allGroups = 10),
            currentGroupLabel = "current 3",
            allGroupsLabel = "all 10",
            destructive = false,
        )
        assertEquals(listOf(BulkScope.CurrentGroup, BulkScope.AllGroups), both.map { it.scope })

        val allOnly = bulkScopeActions(
            counts = BulkScopeCounts(currentGroup = 0, allGroups = 10),
            currentGroupLabel = "current 0",
            allGroupsLabel = "all 10",
            destructive = true,
            confirmation = "cannot undo",
        )
        assertEquals(listOf(BulkScope.AllGroups), allOnly.map { it.scope })
        assertEquals("cannot undo", allOnly.single().confirmation)

        val readOnly = bulkScopeActions(
            counts = BulkScopeCounts(currentGroup = 3, allGroups = 10),
            currentGroupLabel = "current 3",
            allGroupsLabel = "all 10",
            destructive = false,
            confirmation = "cannot undo",
        )
        assertTrue(readOnly.all { it.confirmation == null })
    }
}
