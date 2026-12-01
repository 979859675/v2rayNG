package com.v2ray.ang.ui.main

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.dto.RealPingResult
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.matchesPattern
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.CrashLogStore
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.PatternSyntaxException

internal fun locateProfileGroupId(subscriptionId: String, groups: List<GroupMapItem>): String? {
    // A blank ID in an imported profile means Default; a blank UI group ID means All.
    val groupId = subscriptionId.ifEmpty { AppConfig.DEFAULT_SUBSCRIPTION_ID }
    return groupId.takeIf { id -> groups.any { it.id == id } }
}

internal data class TestResultUpdate(val delayMillis: Long, val country: String?)

internal fun applyTestDelayResults(
    servers: List<ServersCache>,
    updates: Map<String, TestResultUpdate>,
): List<ServersCache> = servers.map { server ->
    val update = updates[server.guid]
    if (update == null || (update.delayMillis == server.testDelayMillis && update.country == server.testCountry)) {
        server
    } else {
        server.copy(testDelayMillis = update.delayMillis, testCountry = update.country)
    }
}

/**
 * Subscription-level writes must skip virtual favorite folders, whose IDs are not storage keys.
 * The default subscription is always included because it owns local profiles; the "All" tab
 * hides it unless its display preference is on, so it cannot be derived from the tabs alone.
 */
internal fun storageGroupIdsForBulkAction(uiGroups: List<GroupMapItem>): List<String> {
    val ids = uiGroups.asSequence()
        .map { it.id }
        .filter { it.isNotEmpty() && !isFavoriteGroupId(it) }
        .distinct()
        .toMutableList()
    // The default subscription holds local profiles; the "All" tab hides it unless enabled.
    ids += AppConfig.DEFAULT_SUBSCRIPTION_ID
    return ids
}

/**
 * GUIDs removed by the duplicate scan. Simple connection profiles are compared by their
 * connection identity, so a profile repeated in two subscriptions collapses to one survivor;
 * complex profiles (policy groups, proxy chains, custom configs) are never treated as duplicates.
 */
internal fun duplicateServerGuids(servers: List<ServersCache>): List<String> {
    val seen = HashSet<ProfileItem>()
    val duplicates = ArrayList<String>()
    servers.forEach { server ->
        val profile = server.profile
        if (!profile.configType.isComplexType()) {
            if (!seen.add(profile.duplicateIdentity())) duplicates += server.guid
        }
    }
    return duplicates
}

/**
 * GUID order for an all-groups run. The worker gets exact GUIDs, so a renamed or removed
 * subscription cannot make it fall back to a stale or partial index, and a profile listed in
 * two groups is tested once.
 */
internal fun allGroupsTestGuids(groups: List<List<String>>): List<String> =
    groups.flatten().distinct()

/** Test runs start from a clean slate so a stale country never outlives its measurement. */
internal fun clearTestResult(server: ServersCache): ServersCache =
    if (server.testDelayMillis == 0L && server.testCountry == null) server
    else server.copy(testDelayMillis = 0L, testCountry = null)

internal fun clearTestResult(row: ServerRowUiModel): ServerRowUiModel =
    if (row.testDelayMillis == 0L && row.testCountry == null) row
    else row.copy(testDelayMillis = 0L, testCountry = null)

internal fun applyTestDelayResultsToRows(
    rows: List<ServerRowUiModel>,
    updates: Map<String, TestResultUpdate>,
): List<ServerRowUiModel> = rows.map { row ->
    val update = updates[row.guid]
    if (update == null || (update.delayMillis == row.testDelayMillis && update.country == row.testCountry)) {
        row
    } else {
        row.copy(testDelayMillis = update.delayMillis, testCountry = update.country)
    }
}

class MainViewModel(
    application: Application,
    private val dataSource: MainDataSource,
    private val savedStateHandle: SavedStateHandle
) : BaseViewModel(application) {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
    private val preloadDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    // ---------- UI state ----------
    private val _uiState = MutableStateFlow(
        MainUiState(
            selectedGroupId = dataSource.getSelectedSubscriptionId(),
            selectedGuid = dataSource.getSelectServer(),
            confirmRemove = dataSource.getConfirmRemove(),
            doubleColumnDisplay = dataSource.getDoubleColumnDisplay(),
            searchQuery = savedStateHandle[SEARCH_QUERY_KEY] ?: ""
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    // ---------- Keyword filtering ----------
    private var filterJob: Job? = null

    // ---------- Groups & cache ----------
    private val cacheMutex = Mutex()
    private val favoriteFolderMutex = Mutex()
    private val groupDataCache = mutableMapOf<String, List<ServersCache>>()
    private val groupUiFlows = ConcurrentHashMap<String, MutableStateFlow<ServerGroupUiState>>()
    private val groupServerFlows = ConcurrentHashMap<String, StateFlow<List<ServersCache>>>()
    private val groupLoadMutexes = ConcurrentHashMap<String, Mutex>()
    private val serverOrderPersistenceJobs = mutableMapOf<String, Job>()

    private var setupGroupJob: Job? = null
    private var preloadJob: Job? = null
    private var selectedGroupLoadJob: Job? = null
    private var reloadJob: Job? = null
    private var testResultFlushJob: Job? = null
    private var testHeartbeatJob: Job? = null
    private val pendingTestResults = linkedMapOf<String, Long>()

    private val testRequests = MainTestRequests()
    private var bulkTestJob: Job? = null

    private val initialPageReady = CompletableDeferred<Unit>()

    internal suspend fun awaitInitialProfilePage() = initialPageReady.await()

    // ---------- Service events ----------
    init {
        collectServiceEvents()
        setupGroupTab()
    }

    private fun collectServiceEvents() {
        viewModelScope.launch {
            dataSource.mainServiceEvent.collect { event ->
                handleServiceEvent(event)
            }
        }
    }

    private fun handleServiceEvent(event: MainServiceEvent) {
        when (event) {
            MainServiceEvent.StateRunning -> updateRunningState(true, clearTestingText = false)
            MainServiceEvent.StateNotRunning -> updateRunningState(false, clearTestingText = false)
            MainServiceEvent.StateStartSuccess -> {
                toastSuccess(R.string.toast_services_success)
                updateRunningState(true)
            }

            is MainServiceEvent.StateStartFailure -> {
                if (!event.message.isNullOrBlank()) {
                    toastError(event.message)
                } else {
                    toastError(R.string.toast_services_failure)
                }
                updateRunningState(false)
            }

            MainServiceEvent.StateStopSuccess -> updateRunningState(false)
            is MainServiceEvent.MeasureDelayResult -> {
                if (!uiState.value.isRunning) return
                _uiState.update { it.copy(isTesting = false, status = MainStatus.ConnectionTest(event.result)) }
            }

            is MainServiceEvent.MeasureConfigSuccess -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                queueTestResult(event.result, request)
            }

            is MainServiceEvent.MeasureConfigNotify -> {
                if (event.requestId == testRequests.bulk?.id) {
                    _uiState.update { it.copy(status = MainStatus.TestProgress(event.progress)) }
                }
            }

            is MainServiceEvent.MeasureConfigFinish -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                val scheduledFlush = testResultFlushJob
                testResultFlushJob = viewModelScope.launch {
                    scheduledFlush?.cancelAndJoin()
                    if (testRequests.bulk?.id != request.id) return@launch
                    flushPendingTestResults(request)
                    onTestsFinished(request.id)
                }
            }

            is MainServiceEvent.MeasureDelayCancelled -> {
                //if (testRequests.completeCurrent(event.requestId)) resetTestStatus()
            }

            is MainServiceEvent.MeasureConfigCancelled -> {
                if (testRequests.completeBulk(event.requestId) != null) {
                    cancelPendingTestResults()
                    resetTestStatus()
                }
            }
        }
    }

    private fun queueTestResult(result: RealPingResult, request: MainTestRequests.Bulk) {
        pendingTestResults[result.guid] = result.delayMillis
        if (testResultFlushJob?.isActive == true) return

        testResultFlushJob = viewModelScope.launch {
            while (pendingTestResults.isNotEmpty()) {
                delay(TEST_RESULT_FLUSH_INTERVAL_MS)
                flushPendingTestResults(request)
            }
        }
    }

    private suspend fun flushPendingTestResults(request: MainTestRequests.Bulk) {
        if (pendingTestResults.isEmpty()) return
        if (testRequests.bulk?.id != request.id) return

        val drained = cacheMutex.withLock {
            val snapshot = pendingTestResults.toMap()
            pendingTestResults.clear()
            snapshot
        }
        if (drained.isEmpty()) return

        // The service persists the probed country before broadcasting the delay result; read it
        // from the owning MMKV store off the main thread so a reload keeps the country as well.
        val countries = withContext(ioDispatcher) {
            drained.keys.associateWith { guid -> dataSource.decodeAffiliationInfo(guid)?.testCountry }
        }
        if (testRequests.bulk?.id != request.id) return
        val updates = drained.mapValues { (guid, delayMillis) ->
            TestResultUpdate(delayMillis, countries[guid])
        }
        val targetGroupIds = when (request.scope) {
            BulkScope.CurrentGroup -> listOf(request.groupId)
            // All-groups results arrive from one worker, so every rendered group must be patched,
            // not just the group the menu was opened from.
            BulkScope.AllGroups -> cacheMutex.withLock {
                (groupDataCache.keys + groupUiFlows.keys).distinct()
            }
        }
        // Only groups that actually hold one of the drained profiles are rebuilt. An all-groups
        // run drains a few results every 500 ms, and rebuilding every cached group on each tick
        // made a large library do far more work than the test did.
        val changedGroupIds = withContext(ioDispatcher) {
            val guids = updates.keys
            targetGroupIds.filter { groupId ->
                sourceGuidList(groupId).any { it in guids }
            }
        }
        if (changedGroupIds.isEmpty()) return
        cacheMutex.withLock {
            changedGroupIds.forEach { groupId ->
                groupDataCache[groupId]?.let { cached ->
                    groupDataCache[groupId] = applyTestDelayResults(cached, updates)
                }
            }
        }
        if (testRequests.bulk?.id != request.id) return
        changedGroupIds.forEach { groupId ->
            mutableServerGroupState(groupId).update { current ->
                current.copy(
                    servers = applyTestDelayResults(current.servers, updates),
                    rows = applyTestDelayResultsToRows(current.rows, updates),
                )
            }
        }
    }

    /**
     * Records that the UI process is still alive while a batch runs.
     *
     * A killed main process left nothing between "test start" and "test finished", so a crash
     * during a batch could not be placed in time. This also fires when no result arrives, which
     * is exactly the stalled case worth catching.
     */
    private fun startTestHeartbeat() {
        testHeartbeatJob?.cancel()
        testHeartbeatJob = viewModelScope.launch {
            while (isActive && testRequests.bulk != null) {
                delay(TEST_HEARTBEAT_INTERVAL_MS)
                if (testRequests.bulk == null) break
                CrashLogStore.event(
                    "ui alive during test: ${testRequests.bulk?.scope} pending=${pendingTestResults.size}"
                )
            }
        }
    }

    /** Persisted guid order for [groupId], including favorite folders. */
    private fun sourceGuidList(groupId: String): List<String> = dataSource.getServerGuidList(groupId)

    internal fun formatStatus(status: MainStatus): String = when (status) {
        MainStatus.Disconnected -> dataSource.getString(R.string.connection_not_connected)
        MainStatus.Connected -> dataSource.getString(R.string.connection_connected)
        MainStatus.Testing -> dataSource.getString(R.string.connection_test_testing)
        is MainStatus.TestProgress -> dataSource.getString(
            R.string.connection_running_task_left,
            status.progress
        )

        is MainStatus.ConnectionTest -> formatConnectionTestResult(status.result)
    }

    private fun formatConnectionTestResult(result: ConnectionTestResult): String {
        val status = if (result.delayMillis >= 0) {
            val delay = dataSource.getString(R.string.server_test_delay_value, result.delayMillis)
            dataSource.getString(R.string.connection_test_available, delay)
        } else {
            val detail = result.errorMessage.ifBlank {
                dataSource.getString(R.string.connection_test_empty_message)
            }
            dataSource.getString(R.string.connection_test_error, detail)
        }

        if (result.delayMillis < 0 || (result.country == null && result.ipAddress == null)) {
            return status
        }

        val unknown = dataSource.getString(R.string.value_unknown)
        return "$status\n(${result.country ?: unknown}) ${result.ipAddress ?: unknown}"
    }

    // ---------- Public state accessors ----------
    fun serversForGroup(groupId: String): StateFlow<List<ServersCache>> =
        groupServerFlows.computeIfAbsent(groupId) {
            val groupState = mutableServerGroupState(groupId)
            groupState
                .map { it.servers }
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
                    initialValue = groupState.value.servers,
                )
        }

    internal fun serverGroupState(groupId: String): StateFlow<ServerGroupUiState> =
        mutableServerGroupState(groupId).asStateFlow()

    private fun mutableServerGroupState(groupId: String): MutableStateFlow<ServerGroupUiState> =
        groupUiFlows.computeIfAbsent(groupId) { MutableStateFlow(ServerGroupUiState()) }

    private fun currentServers(): List<ServersCache> =
        mutableServerGroupState(uiState.value.selectedGroupId).value.servers

    /**
     * Counts for the scope picker. The all-groups count reads storage so it stays correct for
     * groups that were never opened, and it includes local profiles that no tab exposes.
     */
    internal suspend fun computeBulkScopeCounts(): BulkScopeCounts = withContext(ioDispatcher) {
        BulkScopeCounts(
            currentGroup = currentServers().size,
            allGroups = allGroupsTestGuids(
                storageGroupIdsForBulkAction(uiState.value.groups)
                    .map { dataSource.getServerGuidList(it) }
            ).size
        )
    }

    // ---------- Action handler ----------
    fun onAction(action: MainAction) {
        when (action) {
            MainAction.Initialize -> initialize()
            MainAction.RefreshGroups -> setupGroupTab(forceRefresh = true)
            is MainAction.TestAllServers -> testAllRealPing(true, action.scope)
            is MainAction.TestRealAllServers -> testAllRealPing(false, action.scope)
            MainAction.CancelTesting -> cancelAllPing()
            is MainAction.RemoveAllServers -> removeAllServerAsync(action.scope)
            is MainAction.RemoveDuplicateServers -> removeDuplicateServerAsync(action.scope)
            is MainAction.RemoveInvalidServers -> removeInvalidServerAsync(action.scope)
            is MainAction.SortByTestResults -> sortByTestResultsAsync(action.scope)
            MainAction.UpdateSubscriptions -> importConfigViaSub(storageGroupId(uiState.value.selectedGroupId))
            is MainAction.UpdateGroupSubscription -> importConfigViaSub(storageGroupId(action.groupId))
            MainAction.ExportAll -> exportAllAsync()
            is MainAction.SelectGroup -> subscriptionIdChanged(action.groupId)
            is MainAction.SelectServer -> updateSelectedGuid(action.guid)
            is MainAction.RemoveServer -> removeServerAndRefresh(action.guid)
            is MainAction.Search -> filterConfig(action.query)
            is MainAction.ImportBatchConfig -> importBatchConfig(action.configText)
            is MainAction.LocateHandled -> consumeLocateTarget(action.target)
            is MainAction.MoveServer -> moveServer(action)
            is MainAction.ShareQRCode -> {
                val bitmap = dataSource.share2QRCode(action.guid)
                _uiState.update { it.copy(shareQRCodeBitmap = bitmap) }
            }

            MainAction.DismissQRCodeDialog -> {
                _uiState.update { it.copy(shareQRCodeBitmap = null) }
            }

            is MainAction.CreateFavoriteFolder -> mutateFavoriteFolders("create", action.id, action)
            is MainAction.RenameFavoriteFolder -> mutateFavoriteFolders("rename", action.id, action)
            is MainAction.DeleteFavoriteFolder -> mutateFavoriteFolders("delete", action.id, action)
            is MainAction.SetServerFavoriteFolders -> mutateFavoriteFolders("set server folders", action.guid, action)

            MainAction.Exit,
            MainAction.ToggleService,
            MainAction.TestCurrentServer,
            MainAction.ImportQRcode,
            MainAction.ImportClipboard,
            MainAction.ImportConfigLocal,
            is MainAction.ImportManually,
            MainAction.RestartService,
            MainAction.LocateSelectedServer,
            is MainAction.EditServer,
            is MainAction.ShareClipboard,
            is MainAction.ShareFullContent -> {
                // Handled by Activity via its onAction lambda
            }
        }
    }

    /**
     * Folder membership is stored as one MMKV value. Serialize changes by domain ID so two
     * rapid UI actions cannot overwrite each other, then publish the new state through the
     * ViewModel and reload every virtual group from storage.
     */
    private fun mutateFavoriteFolders(operation: String, stableId: String, action: MainAction) {
        viewModelScope.launch(ioDispatcher) {
            favoriteFolderMutex.withLock {
                try {
                    val current = dataSource.getFavoriteFolders()
                    val next = applyFavoriteFolderAction(current, action)
                    if (!shouldPersistFavoriteFolders(current, next)) return@withLock
                    val saved = dataSource.saveFavoriteFolders(next)
                    if (!saved) {
                        LogUtil.e(
                            AppConfig.TAG,
                            "Failed to save favorite folders after $operation: $stableId"
                        )
                        toastError(R.string.toast_failure)
                        return@withLock
                    }
                    val published = favoriteFoldersAfterSave(current, next, saved)
                    _uiState.update { it.copy(favoriteFolders = published) }
                    setupGroupTab(forceRefresh = true).join()
                    toastSuccess(R.string.toast_success)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to $operation favorite folder: $stableId", error)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    // ---------- Initialization ----------
    fun initialize() {
        viewModelScope.launch(preloadDispatcher) {
            try {
                initialPageReady.await()
                delay(32)
                dataSource.initAssets()
                dataSource.syncSubscriptions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Main background initialization failed", error)
            }
        }
    }

    fun refreshUiSettings() {
        _uiState.update {
            it.copy(
                confirmRemove = dataSource.getConfirmRemove(),
                doubleColumnDisplay = dataSource.getDoubleColumnDisplay()
            )
        }
    }

    // ---------- Group & server loading ----------
    private suspend fun buildServersCache(guids: List<String>): List<ServersCache> =
        guids.mapNotNull { guid ->
            currentCoroutineContext().ensureActive()
            val profile = dataSource.decodeServerConfig(guid) ?: return@mapNotNull null
            val affiliation = dataSource.decodeAffiliationInfo(guid)
            ServersCache(
                guid = guid,
                profile = profile.copy(),
                testDelayMillis = affiliation?.testDelayMillis ?: 0L,
                testCountry = affiliation?.testCountry
            )
        }

    private suspend fun loadGroup(
        groupId: String,
        forceRefresh: Boolean = false
    ): List<ServersCache> {
        val loadMutex = groupLoadMutexes.computeIfAbsent(groupId) { Mutex() }
        return loadMutex.withLock {
            if (!forceRefresh) {
                cacheMutex.withLock { groupDataCache[groupId]?.let { return@withLock it } }
            }
            val servers = buildServersCache(dataSource.getServerGuidList(groupId))
            currentCoroutineContext().ensureActive()
            cacheMutex.withLock { groupDataCache[groupId] = servers }
            servers
        }
    }

    private fun applyKeywordFilter(servers: List<ServersCache>, keyword: String): List<ServersCache> {
        if (keyword.isEmpty()) return servers
        val regex = try {
            Regex(keyword, RegexOption.IGNORE_CASE)
        } catch (_: PatternSyntaxException) {
            return servers
        }
        return servers.filter { cache ->
            val profile = cache.profile
            profile.remarks.matchesPattern(regex, keyword) ||
                    profile.description.orEmpty().matchesPattern(regex, keyword) ||
                    profile.server.orEmpty().matchesPattern(regex, keyword) ||
                    profile.configType.name.matchesPattern(regex, keyword)
        }
    }

    private fun updateGroupUi(groupId: String, servers: List<ServersCache>) {
        val keyword = uiState.value.searchQuery.trim()
        val filteredServers = applyKeywordFilter(servers, keyword)
        mutableServerGroupState(groupId).value = ServerGroupUiState(
            servers = filteredServers,
            rows = buildServerRows(groupId, filteredServers),
            isFiltered = keyword.isNotEmpty()
        )
    }

    private fun buildServerRows(groupId: String, servers: List<ServersCache>): List<ServerRowUiModel> {
        val subscriptionRemarks = if (groupId.isEmpty()) {
            servers.asSequence()
                .map { it.profile.subscriptionId }
                .filter { it.isNotEmpty() }
                .distinct()
                .associateWith { subscriptionId ->
                    dataSource.getSubscriptionItem(subscriptionId)?.remarks.orEmpty()
                }
        } else {
            emptyMap()
        }
        return servers.map { server ->
            buildServerRowUiModel(
                server = server,
                subscriptionRemarks = subscriptionRemarks[server.profile.subscriptionId].orEmpty()
            )
        }
    }

    private fun resolveSelectedGroup(groups: List<GroupMapItem>): String {
        val current = uiState.value.selectedGroupId
        val resolved = when {
            groups.isEmpty() -> ""
            groups.any { it.id == current } -> current
            else -> groups.first().id
        }
        if (resolved != current) {
            dataSource.setSelectedSubscriptionId(resolved)
        }
        return resolved
    }

    private fun radialPreloadOrder(groups: List<GroupMapItem>, selectedIndex: Int): List<String> {
        if (groups.isEmpty()) return emptyList()
        val result = ArrayList<String>((groups.size - 1).coerceAtLeast(0))
        for (distance in 1 until groups.size) {
            val right = selectedIndex + distance
            val left = selectedIndex - distance
            if (right in groups.indices) result += groups[right].id
            if (left in groups.indices) result += groups[left].id
        }
        return result
    }

    fun setupGroupTab(forceRefresh: Boolean = false): Job {
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()

        return viewModelScope.launch(ioDispatcher) {
            try {
                if (forceRefresh) {
                    cacheMutex.withLock { groupDataCache.clear() }
                }
                val subscriptionGroups = dataSource.getSubscriptions().map {
                    GroupMapItem(
                        id = it.guid,
                        remarks = it.subscription.remarks,
                    )
                }
                val favoriteFolders = dataSource.getFavoriteFolders()
                val favoriteGroups = favoriteFolders.map { folder ->
                    GroupMapItem(
                        id = favoriteGroupId(folder.id),
                        remarks = dataSource.getString(R.string.favorite_folder_tab, folder.name),
                    )
                }
                val groups = subscriptionGroups + favoriteGroups
                val selectedGroup = resolveSelectedGroup(groups)
                val validIds = groups.mapTo(HashSet()) { it.id }
                groupUiFlows.keys.removeAll { it !in validIds }
                groupServerFlows.keys.removeAll { it !in validIds }
                groupLoadMutexes.keys.removeAll { it !in validIds }

                _uiState.update {
                    it.copy(
                        groups = groups,
                        selectedGroupId = selectedGroup,
                        selectedGuid = dataSource.getSelectServer(),
                        favoriteFolders = favoriteFolders,
                    )
                }
                groups.forEach { mutableServerGroupState(it.id) }

                if (groups.isEmpty()) {
                    cacheMutex.withLock { groupDataCache.clear() }
                    return@launch
                }

                val selectedServers = loadGroup(selectedGroup, forceRefresh)
                updateGroupUi(selectedGroup, selectedServers)

                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }

                val selectedIndex =
                    groups.indexOfFirst { it.id == selectedGroup }.coerceAtLeast(0)
                val preloadOrder = radialPreloadOrder(groups, selectedIndex)
                preloadJob = viewModelScope.launch(preloadDispatcher) {
                    preloadOrder.forEach { groupId ->
                        ensureActive()
                        delay(32)
                        val servers = loadGroup(groupId, forceRefresh)
                        updateGroupUi(groupId, servers)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to set up group tabs", error)
            } finally {
                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }
            }
        }.also { setupGroupJob = it }
    }

    // ---------- Business actions (coroutine-based) ----------
    private fun importBatchConfig(configText: String) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val (count, countSub) = dataSource.importBatchConfig(
                        configText, storageGroupId(uiState.value.selectedGroupId), true
                    )
                    when {
                        count > 0 -> {
                            toast(dataSource.getString(R.string.title_import_config_count, count))
                            setupGroupTab(forceRefresh = true)
                        }

                        countSub > 0 -> setupGroupTab(forceRefresh = true)
                        else -> toastError(R.string.toast_failure)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to import batch config", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun importConfigViaSub(subId: String) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val result = if (subId.isEmpty()) {
                        dataSource.updateConfigViaSubAll()
                    } else {
                        val item = dataSource.getSubscriptionItem(subId) ?: return@withContext
                        dataSource.updateConfigViaSub(SubscriptionCache(subId, item))
                    }
                    when {
                        result.successCount + result.failureCount + result.skipCount == 0 ->
                            toast(R.string.title_update_subscription_no_subscription)

                        result.successCount > 0 && result.failureCount + result.skipCount == 0 ->
                            toast(
                                getQuantityString(
                                    R.plurals.title_update_config_count,
                                    result.configCount,
                                    result.configCount,
                                )
                            )

                        else ->
                            toast(dataSource.getString(R.string.title_update_subscription_result, result.configCount, result.successCount, result.failureCount, result.skipCount))
                    }
                    if (result.configCount > 0) {
                        setupGroupTab(forceRefresh = true)
                        refreshSelectedGuid()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Subscription update failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun exportAllAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val groupId = uiState.value.selectedGroupId
                    val list = if (groupId.isEmpty() && uiState.value.searchQuery.isEmpty()) {
                        dataSource.getServerGuidList("")
                    } else {
                        currentServers().map { it.guid }
                    }
                    val ret = dataSource.shareNonCustomConfigsToClipboard(list)
                    if (ret > 0) {
                        toast(dataSource.getString(R.string.title_export_config_count, ret))
                    } else {
                        toastError(R.string.toast_failure)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Export failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeAllServerAsync(scope: BulkScope) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count =
                        if (scope == BulkScope.CurrentGroup &&
                            uiState.value.selectedGroupId.isEmpty() &&
                            uiState.value.searchQuery.isEmpty()
                        ) {
                            dataSource.removeAllServer()
                        } else {
                            val guids = bulkTargetGuids(scope)
                            guids.forEach { dataSource.removeServer(it) }
                            guids.size
                        }
                    cacheMutex.withLock { groupDataCache.clear() }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete all failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    /**
     * GUIDs a bulk action may touch. A visible group is already filtered by search, so the
     * current scope deletes what the user sees; the all-groups scope always reads full storage.
     */
    private suspend fun bulkTargetGuids(scope: BulkScope): List<String> = when (scope) {
        BulkScope.CurrentGroup -> currentServers().map { it.guid }
        BulkScope.AllGroups -> withContext(ioDispatcher) {
            storageGroupIdsForBulkAction(uiState.value.groups)
                .flatMap { dataSource.getServerGuidList(it) }
                .distinct()
        }
    }

    private fun removeDuplicateServerAsync(scope: BulkScope) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val servers = when (scope) {
                        BulkScope.CurrentGroup -> currentServers()
                        // Scanning group by group keeps the first copy of each identity, so the
                        // survivor stays in the subscription that owns it first.
                        BulkScope.AllGroups -> storageGroupIdsForBulkAction(uiState.value.groups)
                            .flatMap { loadGroup(it) }
                    }
                    val duplicates = duplicateServerGuids(servers)
                    duplicates.forEach { dataSource.removeServer(it) }
                    cacheMutex.withLock { groupDataCache.clear() }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_duplicate_config_count, duplicates.size))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete duplicate failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerAsync(scope: BulkScope) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count = removeInvalidServerInternal(scope)
                    cacheMutex.withLock { groupDataCache.clear() }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete invalid failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerInternal(scope: BulkScope): Int {
        if (scope == BulkScope.AllGroups) {
            return storageGroupIdsForBulkAction(uiState.value.groups)
                .sumOf { dataSource.removeInvalidServersInGroup(it) }
        }
        val visibleServersOnly =
            uiState.value.selectedGroupId.isNotEmpty() || uiState.value.searchQuery.isNotBlank()
        return if (visibleServersOnly) {
            currentServers().sumOf { server ->
                dataSource.removeInvalidServerByGuid(server.guid)
            }
        } else {
            dataSource.removeInvalidServersInGroup("")
        }
    }

    private fun sortByTestResultsAsync(scope: BulkScope) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    sortByTestResultsInternal(scope)
                    cacheMutex.withLock { groupDataCache.clear() }
                    setupGroupTab(forceRefresh = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Sort by test results failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun sortByTestResultsInternal(scope: BulkScope) {
        val state = uiState.value
        // Favorite folders hold their order in the folder payload, so they must go through the
        // group-level API; asking for a subscription list would silently skip them.
        val groups = when {
            scope == BulkScope.AllGroups -> state.groups.map { it.id }.filter { it.isNotEmpty() }
            else -> listOf(state.selectedGroupId)
        }
        groups.forEach { groupId ->
            when {
                isFavoriteGroupId(groupId) -> dataSource.sortGroupByTestResults(groupId)
                groupId.isEmpty() -> dataSource.getSubsList().forEach { dataSource.sortByTestResultsForSub(it) }
                else -> dataSource.sortGroupByTestResults(groupId)
            }
        }
    }

    fun subscriptionIdChanged(id: String) {
        if (_uiState.value.groups.none { it.id == id }) return
        mutableServerGroupState(id)
        if (uiState.value.selectedGroupId != id) {
            dataSource.setSelectedSubscriptionId(id)
            _uiState.update { it.copy(selectedGroupId = id) }
        }
        selectedGroupLoadJob?.cancel()
        selectedGroupLoadJob = viewModelScope.launch(ioDispatcher) {
            try {
                updateGroupUi(id, loadGroup(id))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to load selected group: $id", error)
            }
        }
    }

    fun reloadAllGroups(groupIds: List<String>) {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch(preloadDispatcher) {
            val selected = uiState.value.selectedGroupId
            val order = buildList {
                if (selected in groupIds) add(selected)
                addAll(groupIds.filter { it != selected })
            }
            order.forEachIndexed { index, groupId ->
                ensureActive()
                if (index > 0) delay(32)
                updateGroupUi(groupId, loadGroup(groupId, forceRefresh = true))
            }
        }
    }

    fun filterConfig(keyword: String) {
        if (keyword == uiState.value.searchQuery) return
        savedStateHandle[SEARCH_QUERY_KEY] = keyword
        _uiState.update { it.copy(searchQuery = keyword) }
        filterJob?.cancel()
        filterJob = viewModelScope.launch(defaultDispatcher) {
            delay(300)
            val snapshot = cacheMutex.withLock { groupDataCache.toMap() }
            ensureActive()
            snapshot.forEach { (groupId, servers) ->
                ensureActive()
                updateGroupUi(groupId, servers)
            }
        }
    }

    fun updateSelectedGuid(guid: String) {
        dataSource.setSelectServer(guid)
        _uiState.update { it.copy(selectedGuid = guid) }
    }

    fun refreshSelectedGuid() {
        _uiState.update { it.copy(selectedGuid = dataSource.getSelectServer()) }
    }

    fun removeServerAndRefresh(guid: String) {
        if (guid == uiState.value.selectedGuid) {
            toast(R.string.toast_action_not_allowed)
            return
        }
        viewModelScope.launch(ioDispatcher) {
            dataSource.removeServer(guid)
            cacheMutex.withLock { groupDataCache.clear() }
            setupGroupTab(forceRefresh = true).join()
        }
    }

    private fun moveServer(action: MainAction.MoveServer) {
        val groupId = action.groupId
        val groupFlow = groupUiFlows[groupId] ?: return
        val current = groupFlow.value
        if (!current.canReorder(groupId, uiState.value.searchQuery)) return
        groupFlow.value = current.moveServer(action.fromGuid, action.toGuid) ?: return
        // Keep immediate D-pad feedback, but apply queued moves by GUID to the stored index.
        val previousPersistenceJob = serverOrderPersistenceJobs[groupId]
        serverOrderPersistenceJobs[groupId] = viewModelScope.launch {
            previousPersistenceJob?.join()
            val saved = withContext(ioDispatcher) {
                try {
                    val order = dataSource.moveServerInGroup(groupId, action.fromGuid, action.toGuid)
                    cacheMutex.withLock {
                        val cached = groupDataCache.remove(groupId)?.associateBy { it.guid }
                        if (order != null && cached != null && order.size == cached.size && order.all(cached::containsKey)) {
                            groupDataCache[groupId] = order.map(cached::getValue)
                        }
                    }
                    order != null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to save profile order for group: $groupId", error)
                    false
                }
            }
            if (serverOrderPersistenceJobs[groupId] == coroutineContext[Job]) {
                serverOrderPersistenceJobs.remove(groupId)
                if (!saved) setupGroupTab(forceRefresh = true)
            }
        }
    }

    // ---------- Testing ----------
    fun cancelAllPing() {
        bulkTestJob?.cancel()
        bulkTestJob = null
        testHeartbeatJob?.cancel()
        testHeartbeatJob = null
        testRequests.cancelBulk()
        testRequests.invalidateCurrent()
        cancelPendingTestResults()
        resetTestStatus()
        dataSource.cancelAllPing()
    }

    private fun resetTestStatus() {
        _uiState.update {
            it.copy(
                isTesting = testRequests.isTesting,
                status = if (testRequests.isTesting) MainStatus.Testing
                else if (it.isRunning) MainStatus.Connected else MainStatus.Disconnected
            )
        }
    }

    fun testAllRealPing(onlyTcp: Boolean = false, scope: BulkScope = BulkScope.CurrentGroup) {
        cancelAllPing()
        val groupId = uiState.value.selectedGroupId
        if (scope == BulkScope.AllGroups) {
            startAllGroupsRealPing(onlyTcp)
            return
        }
        val servers = currentServers()
        if (servers.isEmpty()) {
            return
        }
        val serverGuids = servers.map { it.guid }
        mutableServerGroupState(groupId).update { current ->
            current.copy(
                servers = current.servers.map { server ->
                    if (server.testDelayMillis == 0L && server.testCountry == null) server
                    else server.copy(testDelayMillis = 0L, testCountry = null)
                },
                rows = current.rows.map { row ->
                    if (row.testDelayMillis == 0L && row.testCountry == null) row
                    else row.copy(testDelayMillis = 0L, testCountry = null)
                }
            )
        }
        val request = testRequests.beginBulk(groupId)
        CrashLogStore.event("ping test start: ${serverGuids.size} profiles onlyTcp=$onlyTcp")
        startTestHeartbeat()
        // A favorite folder has no subscription index, so the worker must receive exact GUIDs
        // and must not run subscription-level auto-cleanup/sort with a virtual group ID.
        val virtualFolder = isFavoriteGroupId(groupId)
        val message = TestServiceMessage(
            key = AppConfig.MSG_MEASURE_CONFIG_START,
            subscriptionId = storageGroupId(groupId),
            serverGuids = if (virtualFolder || uiState.value.searchQuery.isNotEmpty()) serverGuids else emptyList(),
            onlyTcp = onlyTcp
        )
        _uiState.update {
            it.copy(
                isTesting = true,
                status = MainStatus.Testing
            )
        }
        bulkTestJob = viewModelScope.launch {
            withContext(ioDispatcher) {
                dataSource.clearAllTestDelayResults(serverGuids)
                val resetGuids = serverGuids.toHashSet()
                cacheMutex.withLock {
                    groupDataCache[groupId]?.let { cached ->
                        groupDataCache[groupId] = cached.map { server ->
                            if (server.guid !in resetGuids || (server.testDelayMillis == 0L && server.testCountry == null)) server
                            else server.copy(testDelayMillis = 0L, testCountry = null)
                        }
                    }
                }
            }
            dataSource.sendMsg2TestService(message, request.id)
        }
    }

    /**
     * Tests every subscription plus local profiles. The worker receives exact GUIDs because
     * subscription-level auto-cleanup would silently skip the default subscription, and the
     * requested auto-clean/auto-sort preferences are applied here once for every group.
     */
    private fun startAllGroupsRealPing(onlyTcp: Boolean) {
        val groupId = uiState.value.selectedGroupId
        val groupIds = storageGroupIdsForBulkAction(uiState.value.groups)
        bulkTestJob = viewModelScope.launch {
            val ids = withContext(ioDispatcher) {
                allGroupsTestGuids(groupIds.map { dataSource.getServerGuidList(it) })
            }
            // An empty library must not enter the testing state at all. A newer test cannot
            // race in here: starting one cancels this job first.
            if (ids.isEmpty()) return@launch
            val request = testRequests.beginBulk(groupId, BulkScope.AllGroups)
            CrashLogStore.event("all-groups test start: ${ids.size} profiles")
            startTestHeartbeat()
            _uiState.update {
                it.copy(
                    isTesting = true,
                    status = MainStatus.Testing
                )
            }
            try {
                withContext(ioDispatcher) {
                    dataSource.clearAllTestDelayResults(ids)
                    cacheMutex.withLock {
                        groupDataCache.keys.toList().forEach { cachedGroupId ->
                            groupDataCache[cachedGroupId]?.let { cached ->
                                groupDataCache[cachedGroupId] = cached.map { clearTestResult(it) }
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A crash report for a test that dies before any result arrives.
                CrashLogStore.record(app, "all-groups test start", error)
                toastError(R.string.toast_failure)
                testRequests.completeBulk(request.id)
                resetTestStatus()
                return@launch
            }
            mutableServerGroupState(groupId).update { current ->
                current.copy(
                    servers = current.servers.map { clearTestResult(it) },
                    rows = current.rows.map { clearTestResult(it) },
                )
            }
            dataSource.sendMsg2TestService(
                TestServiceMessage(
                    key = AppConfig.MSG_MEASURE_CONFIG_START,
                    subscriptionId = "",
                    serverGuids = ids,
                    onlyTcp = onlyTcp
                ),
                request.id
            )
        }
    }

    private fun cancelPendingTestResults() {
        testResultFlushJob?.cancel()
        testResultFlushJob = null
        pendingTestResults.clear()
    }

    fun testCurrentServerRealPing() {
        if (!uiState.value.isRunning) return
        _uiState.update { it.copy(isTesting = true, status = MainStatus.Testing) }
        dataSource.testCurrentServerRealPing("")
    }

    private fun onTestsFinished(requestId: String) {
        val request = testRequests.completeBulk(requestId) ?: return
        testHeartbeatJob?.cancel()
        testHeartbeatJob = null
        CrashLogStore.event("test finished: scope=${request.scope}")
        resetTestStatus()
        // Capture where the user is looking before the list is reordered, so the profile they
        // were watching can be scrolled back into view instead of jumping to the top.
        val keepVisible = _uiState.value.selectedGuid?.let { LocateTarget(request.groupId, it) }
        viewModelScope.launch(ioDispatcher) {
            try {
                if (dataSource.getAutoRemoveInvalidAfterTest()) {
                    removeInvalidAfterTest(request)
                }
                if (dataSource.getAutoSortAfterTest()) {
                    sortAfterTest(request)
                }
                cacheMutex.withLock { groupDataCache.clear() }
                reloadAllGroups(_uiState.value.groups.map { it.id })
                if (keepVisible != null) {
                    _uiState.update { it.copy(locateTarget = keepVisible) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Auto-clean/sort and the reload happen right after a test; a failure here used
                // to disappear into logcat, which a killed process cannot keep.
                CrashLogStore.record(app, "post-test cleanup", error)
                toastError(R.string.toast_failure)
            }
        }
    }

    private fun removeInvalidAfterTest(request: MainTestRequests.Bulk) {
        if (request.scope == BulkScope.AllGroups) {
            storageGroupIdsForBulkAction(uiState.value.groups)
                .forEach { dataSource.removeInvalidServersInGroup(it) }
            return
        }
        dataSource.removeInvalidServersInGroup(storageGroupId(request.groupId))
    }

    /**
     * Reorders whatever the finished run measured.
     *
     * The test service used to sort per subscription while it ran, which silently skipped local
     * profiles, the "all groups" tab and favorite folders. Working from the request scope here
     * gives single-group and all-groups runs the same behaviour, including folders.
     */
    private fun sortAfterTest(request: MainTestRequests.Bulk) {
        if (request.scope == BulkScope.AllGroups) {
            // The "all groups" tab has no stored order, so every group it draws is sorted.
            uiState.value.groups
                .map { it.id }
                .filter { it.isNotEmpty() }
                .forEach { dataSource.sortGroupByTestResults(it) }
            return
        }
        dataSource.sortGroupByTestResults(request.groupId)
    }

    fun triggerLocateSelectedServer() {
        viewModelScope.launch(ioDispatcher) {
            val selected = dataSource.getSelectServer() ?: return@launch
            val profile = dataSource.decodeServerConfig(selected) ?: return@launch
            val groupId = locateProfileGroupId(profile.subscriptionId, uiState.value.groups) ?: return@launch
            updateGroupUi(groupId, loadGroup(groupId))
            if (_uiState.value.selectedGroupId != groupId) {
                dataSource.setSelectedSubscriptionId(groupId)
            }
            val target = LocateTarget(groupId, selected)
            _uiState.update {
                it.copy(selectedGroupId = groupId, locateTarget = target)
            }
        }
    }

    private fun consumeLocateTarget(target: LocateTarget) {
        _uiState.update { state ->
            if (state.locateTarget == target) state.copy(locateTarget = null) else state
        }
    }

    // ---------- Running state ----------
    private fun updateRunningState(running: Boolean, clearTestingText: Boolean = true) {
        if (!running || clearTestingText) testRequests.invalidateCurrent()
        _uiState.update { state ->
            state.copy(
                isRunning = running,
                isTesting = testRequests.isTesting,
                status = if (!clearTestingText && state.isRunning == running) state.status
                else if (running) MainStatus.Connected else MainStatus.Disconnected
            )
        }
    }

    override fun onCleared() {
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()
        reloadJob?.cancel()
        filterJob?.cancel()
        cancelAllPing()
        dataSource.close()
        super.onCleared()
    }

    // ---------- Factory ----------
    class Factory(private val application: Application, private val dataSource: MainDataSource) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
                return MainViewModel(application, dataSource, extras.createSavedStateHandle()) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }

    private companion object {
        const val SEARCH_QUERY_KEY = "main_search_query"
        const val TEST_RESULT_FLUSH_INTERVAL_MS = 500L
        /** How often a running batch proves the UI process is still alive. */
        private const val TEST_HEARTBEAT_INTERVAL_MS = 5_000L
    }
}
