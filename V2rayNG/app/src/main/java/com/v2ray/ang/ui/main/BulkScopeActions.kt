package com.v2ray.ang.ui.main

/**
 * One offer in the scope picker. [destructive] switches the label to the error colour because
 * the same tap both picks the scope and confirms an irreversible delete.
 */
data class BulkScopeAction(
    val scope: BulkScope,
    val label: String,
    val destructive: Boolean,
    /** Second line stating what the tap will delete; destructive offers only. */
    val confirmation: String? = null,
)

/**
 * Two offers, current group first, so the familiar single-group behaviour stays the first and
 * easiest target. The current-group offer is omitted when the tab holds nothing to act on,
 * which is the case for an empty group or a search that matches no profile.
 */
internal fun bulkScopeActions(
    counts: BulkScopeCounts,
    currentGroupLabel: String,
    allGroupsLabel: String,
    destructive: Boolean,
    confirmation: String? = null,
): List<BulkScopeAction> = buildList {
    val confirmText = confirmation?.takeIf { destructive }
    if (counts.currentGroup > 0) {
        add(BulkScopeAction(BulkScope.CurrentGroup, currentGroupLabel, destructive, confirmText))
    }
    add(BulkScopeAction(BulkScope.AllGroups, allGroupsLabel, destructive, confirmText))
}
