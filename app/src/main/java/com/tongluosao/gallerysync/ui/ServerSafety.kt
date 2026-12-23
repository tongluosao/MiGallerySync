package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.BackupMode
import com.tongluosao.gallerysync.core.WebDavClient
import java.net.URI
import java.util.UUID

internal object ServerSafety {
    /** A path edit on the same server can keep the login. A new origin needs its own. */
    fun sameServer(before: String, after: String): Boolean {
        if (before.trim() == after.trim()) return true
        if (!BackupMode.ready(before) || !BackupMode.ready(after)) return false
        val a = URI(before.trim())
        val b = URI(after.trim())
        fun URI.effectivePort() = if (port != -1) port else if (scheme.equals("https", true)) 443 else 80
        return a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) &&
            a.effectivePort() == b.effectivePort()
    }

    /** Only clean up our own successful write. A failed PUT never authorizes a DELETE. */
    fun probe(directory: String, put: (String, ByteArray) -> Unit, cleanup: (String) -> Unit) {
        val name = ".migallerysync_probe_" + UUID.randomUUID()
        val path = WebDavClient.joinPath(directory, name)
        put(path, name.toByteArray())
        cleanup(path)
    }
}
