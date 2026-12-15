package dev.tsdroid.ui.screen

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tsdroid.data.AppLog
import dev.tsdroid.han.R
import dev.tsdroid.ui.component.CrashReport
import dev.tsdroid.ui.component.truncateForClipboard
import dev.tsdroid.ui.theme.LocalReducedMotion
import kotlinx.coroutines.launch

/** In-app log viewer: 设置 → 更多 → 日志. The ring buffer plus this process's logcat, read on demand. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(
    onBack: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val reducedMotion = LocalReducedMotion.current

    val refresh = {
        scope.launch {
            AppLog.refresh()
            if (AppLog.logcatReadFailed) {
                Toast.makeText(context, R.string.diag_log_logcat_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Opening the screen reads the process's own logcat (native output included)
    LaunchedEffect(Unit) {
        refresh()
    }

    // Keep the newest line in view as logs stream in
    LaunchedEffect(AppLog.lines.size) {
        if (AppLog.lines.isNotEmpty()) {
            val last = AppLog.lines.size - 1
            if (reducedMotion) listState.scrollToItem(last) else listState.animateScrollToItem(last)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diag_log_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    IconButton(onClick = { refresh() }) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.refresh))
                    }
                    IconButton(onClick = {
                        // 整份日志可能远超 Binder 事务能承载的大小：与崩溃报告同一上限
                        val copied = CrashReport(truncateForClipboard(AppLog.lines.joinToString("\n")), shortened = false)
                            .copyTo { clipboard.setText(AnnotatedString(it)) }
                        Toast.makeText(
                            context,
                            if (copied) R.string.common_copied else R.string.diag_log_copy_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.common_copy))
                    }
                    IconButton(onClick = { AppLog.clear() }) {
                        Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.common_delete))
                    }
                },
            )
        },
    ) { padding ->
        if (AppLog.lines.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = stringResource(R.string.diag_log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(MaterialTheme.colorScheme.surface),
                state = listState,
            ) {
                items(AppLog.lines) { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                        ),
                        color = when {
                            line.contains(" E/") -> Color(0xFFEF5350)
                            line.contains(" W/") -> Color(0xFFFFB300)
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }
}
