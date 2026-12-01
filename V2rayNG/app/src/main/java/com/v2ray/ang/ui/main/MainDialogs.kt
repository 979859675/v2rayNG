package com.v2ray.ang.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.R
import com.v2ray.ang.ui.compose.BulkScopeDialog
import com.v2ray.ang.ui.compose.DeleteConfirmDialog

data class ServerDeleteTarget(
    val guid: String,
    val profileName: String,
) {
    companion object {
        val Saver = listSaver<ServerDeleteTarget?, String>(
            save = { target -> target?.let { listOf(it.guid, it.profileName) }.orEmpty() },
            restore = { ServerDeleteTarget(it[0], it[1]) },
        )
    }
}

@Composable
fun MainDialogs(
    showRemoveConfirm: ServerDeleteTarget?,
    onDismissRemove: () -> Unit,
    onConfirmRemove: (String) -> Unit,
    bulkScope: MainMoreMenuAction? = null,
    bulkScopeActions: List<BulkScopeAction> = emptyList(),
    onDismissBulkScope: () -> Unit = {},
    onBulkScopeSelected: (BulkScope) -> Unit = {},
) {
    // The picker carries the confirmation for destructive actions, so it replaces rather than
    // stacks on top of the single-choice dialogs.
    if (bulkScope != null) {
        BulkScopeDialog(
            title = stringResource(R.string.bulk_action_scope_title),
            actions = bulkScopeActions,
            onDismiss = onDismissBulkScope,
            onSelected = onBulkScopeSelected
        )
        return
    }
    showRemoveConfirm?.let { target ->
        DeleteConfirmDialog(
            message = stringResource(R.string.confirm_delete_profile),
            itemName = target.profileName,
            onConfirm = { onConfirmRemove(target.guid) },
            onDismiss = onDismissRemove
        )
    }
}
