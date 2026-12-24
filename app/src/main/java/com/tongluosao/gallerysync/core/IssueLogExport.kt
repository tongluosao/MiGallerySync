package com.tongluosao.gallerysync.core

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.util.UUID

/** Read only bounded tails of module logs. No config, crash dump or raw temp file. */
internal class IssueLogReader(
    private val root: RootShell = SuRootShell(timeoutMs = 6000),
    private val local: RootShell = SuRootShell(binary = "/system/bin/sh", timeoutMs = 4000)
) {
    fun read(native: Boolean): Map<IssueLog.Source, String> {
        val logs = mutableMapOf<IssueLog.Source, String>()
        val logcat = "/system/bin/logcat -d -v epoch -s MiGallerySync:V 2>/dev/null | tail -c 131072"
        val script = if (native) """
            cd /data/data/com.miui.gallery || exit 1
            tail -c 196608 files/mgs/engine.log 2>/dev/null
            echo
            echo __MGS_NATIVE__
            tail -c 65536 cache/mgs-native.log 2>/dev/null
            echo
            echo __MGS_QUEUE__
            tail -c 131072 files/mgs/queue.jsonl 2>/dev/null
            echo
            echo __MGS_MODULE__
            $logcat
        """.trimIndent() else logcat
        val result = runCatching { root.exec(script) }.getOrNull()?.takeIf { it.ok }?.output.orEmpty()
        if (native) {
            val sections = result.split("\n__MGS_NATIVE__\n", "\n__MGS_QUEUE__\n", "\n__MGS_MODULE__\n", limit = 4)
            if (sections.size == 4) {
                logs[IssueLog.Source.ENGINE] = sections[0]
                logs[IssueLog.Source.NATIVE] = sections[1]
                logs[IssueLog.Source.QUEUE] = sections[2]
                logs[IssueLog.Source.MODULE] = sections[3]
            }
        } else logs[IssueLog.Source.MODULE] = result
        if (!IssueLog.hasModuleEvent(logs[IssueLog.Source.MODULE].orEmpty())) {
            logs[IssueLog.Source.MODULE] = runCatching { local.execRaw(logcat) }
                .getOrNull()?.takeIf { it.ok }?.output.orEmpty()
        }
        return logs
    }
}

internal object IssueLogExport {
    data class Saved(val name: String, val events: Int)

    fun export(context: Context, snapshot: IssueLog.Snapshot): Saved {
        @Suppress("DEPRECATION")
        fun version(pkg: String) = runCatching { context.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull()
        val log = IssueLog.build(snapshot, Build.VERSION.SDK_INT, version(context.packageName),
            version("com.miui.gallery"), IssueLogReader().read(snapshot.native))
        val name = "MiGallerySync-" + UUID.randomUUID().toString().take(12) + ".txt"
        if (Build.VERSION.SDK_INT >= 29) publish(context, name, log) else legacy(name, log)
        return Saved(name, log.events)
    }

    @RequiresApi(29)
    private fun publish(context: Context, name: String, log: IssueLog) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(log.text.toByteArray()) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
        } catch (error: Exception) {
            try { resolver.delete(uri, null, null) } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun legacy(name: String, log: IssueLog) {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        check(downloads.isDirectory || downloads.mkdirs())
        val file = File(downloads, name)
        check(file.createNewFile())
        try {
            file.writeText(log.text)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }
}
