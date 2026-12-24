package com.tongluosao.gallerysync.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.animateContentSize
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.IssueLog
import com.tongluosao.gallerysync.core.IssueLogExport
import com.tongluosao.gallerysync.core.NativeStatusRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Belongs to the settings host, so scrolling the row off screen does not cancel an export. */
internal class IssueLogModel(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var message by mutableIntStateOf(R.string.export_log_summary)
        private set
    var saved by mutableStateOf<IssueLogExport.Saved?>(null)
        private set

    fun denied() { message = R.string.export_log_denied }

    fun start(context: Context, snapshot: IssueLog.Snapshot) {
        if (busy) return
        busy = true
        message = R.string.export_log_busy
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { IssueLogExport.export(context, snapshot) }
                saved = file
                message = if (file.events == 0) R.string.export_log_empty else R.string.export_log_saved
            } catch (_: SecurityException) {
                denied()
            } catch (_: Exception) {
                message = R.string.export_log_failed
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun IssueLogCard(settings: SettingsModel, mirror: NativeMirrorModel, native: Boolean,
                          repository: NativeStatusRepository) {
    val context = LocalContext.current.applicationContext
    val export = settings.issueLog
    fun start() {
        fun enabled(section: String) = (mirror.document?.get(section) as? Map<*, *>)?.get("enabled") as? Boolean
        export.start(context, IssueLog.Snapshot(native, settings.ready, settings.backupEnabled,
            settings.wifiOnly, settings.quotaConfigured, repository.state.value, enabled("scan"), enabled("restore")))
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else export.denied()
    }
    SettingsGroup(R.string.group_issue_log) {
        BasicComponent(
            modifier = Modifier.animateContentSize().semantics { liveRegion = LiveRegionMode.Polite },
            title = stringResource(R.string.export_log_title),
            summary = stringResource(export.message, export.saved?.name.orEmpty(), export.saved?.events ?: 0),
            enabled = !export.busy,
            startAction = {
                Icon(painter = rememberSymbolPainter(MiuixIcons.Symbol.Download), contentDescription = null,
                    tint = MiuixTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
            },
            onClick = {
                val write = Manifest.permission.WRITE_EXTERNAL_STORAGE
                if (Build.VERSION.SDK_INT < 29 && context.checkSelfPermission(write) != PackageManager.PERMISSION_GRANTED) {
                    permission.launch(write)
                } else start()
            }
        )
    }
}
