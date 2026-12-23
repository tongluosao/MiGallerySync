package com.tongluosao.gallerysync.ui

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import com.tongluosao.gallerysync.core.BackupMode
import com.tongluosao.gallerysync.core.Logger
import com.tongluosao.gallerysync.core.NativeConfigStore
import com.tongluosao.gallerysync.core.SuRootShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object MediaBackupPolicy {
    fun enabled(doc: Map<String, Any?>?): Boolean =
        doc?.get("mode") == "upload" &&
            (doc["scan"] as? Map<*, *>)?.get("enabled") == true &&
            (doc["restore"] as? Map<*, *>)?.get("enabled") != true &&
            BackupMode.ready((doc["webdav"] as? Map<*, *>)?.get("url") as? String)
}

// Android cannot persist jobs with content triggers. Retain only the opt-in bit.
class MediaBackupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)
            MediaBackupJob.arm(context)
    }
}

/** MediaStore wakes a cold native engine. A running engine handles file events itself. */
class MediaBackupJob : JobService() {
    private var task: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        task = CoroutineScope(Dispatchers.Main).launch {
            val retry = withContext(Dispatchers.IO) {
                runCatching {
                    if (!optedIn(this@MediaBackupJob) || LoopbackEngineProbe().listening())
                        return@runCatching false
                    // Never use a URI supplied by a notification or a path from config.
                    val read = NativeConfigStore().read()
                    if (read is NativeConfigStore.Read.Unavailable) return@runCatching true
                    if (!MediaBackupPolicy.enabled((read as? NativeConfigStore.Read.Present)?.document)
                        || !optedIn(this@MediaBackupJob)) return@runCatching false
                    val result = SuRootShell().exec(
                        "if ! pidof com.miui.gallery >/dev/null; then " +
                            "content gettype --uri content://com.miui.gallery.cloud.provider/cloud >/dev/null; fi; " +
                            "pidof com.miui.gallery >/dev/null"
                    )
                    if (result.ok) Logger.i("event=media_backup_wake ok=1")
                    else Logger.w("event=media_backup_wake ok=0")
                    !result.ok
                }.getOrElse {
                    Logger.w("event=media_backup_wake ok=0")
                    true
                }
            }
            task = null
            // Replace a consumed content trigger before finishing so subsequent saves are observed.
            if (!retry) arm(this@MediaBackupJob, replace = true)
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        task = null
        return optedIn(this)
    }

    companion object {
        private const val ID = 47241
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("media_backup", Context.MODE_PRIVATE)
        private fun optedIn(ctx: Context) = prefs(ctx).getBoolean("enabled", false)

        fun configure(ctx: Context, doc: Map<String, Any?>?) {
            val active = MediaBackupPolicy.enabled(doc)
            prefs(ctx).edit().putBoolean("enabled", active).apply()
            if (active) arm(ctx) else ctx.getSystemService(JobScheduler::class.java)?.cancel(ID)
        }

        fun arm(ctx: Context, replace: Boolean = false) {
            if (!optedIn(ctx)) return
            val scheduler = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (!replace && scheduler.getPendingJob(ID) != null) return
            val job = JobInfo.Builder(ID, ComponentName(ctx, MediaBackupJob::class.java))
            for (uri in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
                job.addTriggerContentUri(JobInfo.TriggerContentUri(uri,
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
            }
            val info = job.setTriggerContentUpdateDelay(1500).setTriggerContentMaxDelay(6000)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build()
            if (runCatching { scheduler.schedule(info) }.getOrNull() != JobScheduler.RESULT_SUCCESS)
                Logger.w("event=media_backup_schedule ok=0")
        }
    }
}
