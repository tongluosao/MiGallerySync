package com.tongluosao.gallerysync.core

import java.net.URI

/** Shared by the restore editor, engine editor and normal settings. */
object BackupMode {
    fun ready(url: String?): Boolean = runCatching {
        val uri = URI(url?.trim().orEmpty())
        uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null &&
            (uri.port == -1 || uri.port in 1..65535)
    }.getOrDefault(false)

    fun restoring(mode: Any?) = mode == RestoreConfig.MODE_RESTORE_TEST ||
        mode == RestoreConfig.MODE_RESTORE_DCIM

    fun apply(out: MutableMap<String, Any?>) {
        val restore = out["restore"] as? Map<*, *>
        if (restore?.get("enabled") == true) {
            out["mode"] = RestoreConfig.fromDocument(out).engineMode()
            return
        }
        val url = (out["webdav"] as? Map<*, *>)?.get("url") as? String
        val scan = out["scan"] as? Map<*, *>
        out["mode"] = if (scan?.get("enabled") == true && ready(url)) "upload" else "read_only"
    }
}
