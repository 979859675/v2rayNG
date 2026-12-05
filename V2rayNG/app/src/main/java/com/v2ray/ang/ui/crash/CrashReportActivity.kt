package com.v2ray.ang.ui.crash

import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.ItemDivider
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Shows the reports written when the app died, so a failure can be handed over as a file instead
 * of a description.
 */
class CrashReportActivity : BaseComponentActivity() {

    private val viewModel: CrashReportViewModel by viewModels()

    @Composable
    override fun ScreenContent() {
        CrashReportScreen(
            viewModel = viewModel,
            onBackClick = { finish() },
            onShare = { file -> shareReport(file) }
        )
    }

    private fun shareReport(file: File) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = try {
                val shareDir = File(cacheDir, "shared_reports").apply { mkdirs() }
                shareDir.listFiles()?.forEach { it.delete() }
                val target = File(shareDir, file.name)
                target.writeText(file.readText(), Charsets.UTF_8)
                val uri = FileProvider.getUriForFile(
                    this@CrashReportActivity,
                    "${packageName}.cache",
                    target
                )
                uri to target.name
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to share crash report", error)
                withContext(Dispatchers.Main) { toastError(R.string.toast_failure) }
                return@launch
            }

            withContext(Dispatchers.Main) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, result.first)
                    putExtra(Intent.EXTRA_SUBJECT, result.second)
                    putExtra(Intent.EXTRA_TITLE, result.second)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newUri(contentResolver, result.second, result.first)
                }
                startActivity(
                    Intent.createChooser(send, getString(R.string.crash_report_share))
                )
            }
        }
    }
}

@Composable
fun CrashReportScreen(
    viewModel: CrashReportViewModel,
    onBackClick: () -> Unit,
    onShare: (File) -> Unit
) {
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val reports by viewModel.reports.collectAsStateWithLifecycle()
    var opened by remember { mutableStateOf<File?>(null) }

    // Opening the screen is the moment an incident recorded while the app was closed becomes
    // visible, so a harvest is always attempted rather than only on a cold start.
    LaunchedEffect(Unit) { viewModel.refresh() }

    val current = opened
    if (current != null) {
        BackHandler { opened = null }
        ReportDetail(
            viewModel = viewModel,
            file = current,
            onBackClick = { opened = null },
            onShare = { onShare(current) }
        )
        return
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.title_crash_report),
                onBackClick = onBackClick,
                isLoading = isLoading,
                actions = {
                    IconButton(onClick = { viewModel.refresh() }) {
                        Icon(
                            painterResource(R.drawable.ic_refresh_24dp),
                            contentDescription = stringResource(R.string.acc_refresh)
                        )
                    }
                    IconButton(onClick = { viewModel.deleteAll() }) {
                        Icon(
                            painterResource(R.drawable.ic_delete_24dp),
                            contentDescription = stringResource(R.string.acc_delete)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        if (reports.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp)
            ) {
                Text(
                    text = stringResource(R.string.crash_report_empty),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.crash_report_empty_hint),
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(modifier = Modifier.height(20.dp))
                Text(
                    text = "Diagnostics",
                    style = MaterialTheme.typography.labelLarge
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = viewModel.diagnostics(),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .navigationBarsPadding()
            ) {
                items(items = reports, key = { it.title }) { report ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { opened = report.file }
                            .padding(16.dp)
                    ) {
                        Text(text = report.title, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = report.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    ItemDivider()
                }
            }
        }
    }
}

@Composable
private fun ReportDetail(
    viewModel: CrashReportViewModel,
    file: File,
    onBackClick: () -> Unit,
    onShare: () -> Unit
) {
    val content = remember(file) { viewModel.read(file) }
    val scrollState = rememberScrollState()

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = file.name,
                onBackClick = onBackClick,
                actions = {
                    IconButton(onClick = onShare) {
                        Icon(
                            painterResource(R.drawable.ic_share_24dp),
                            contentDescription = stringResource(R.string.crash_report_share)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(12.dp)
        ) {
            Text(text = content, style = MaterialTheme.typography.bodySmall)
        }
    }
}
