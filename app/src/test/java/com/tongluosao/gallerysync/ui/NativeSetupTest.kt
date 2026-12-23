package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeConfigScript
import com.tongluosao.gallerysync.core.NativeConfigStore
import com.tongluosao.gallerysync.core.RootShell
import com.tongluosao.gallerysync.core.ShellResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class NativeSetupTest {
    private class MemoryShell : RootShell {
        var file = NativeConfigScript.MISSING_MARKER
        var writes = 0
        override fun exec(script: String, stdin: String?): ShellResult {
            if (stdin == null) return ShellResult(0, file)
            file = stdin
            writes++
            return ShellResult(0, "")
        }
    }
    private val shell = MemoryShell()
    private val store = NativeConfigStore(shell)
    private val io = Dispatchers.Unconfined
    private val server = SettingsMirror.Snapshot(baseUrl = "https://dav.example", username = "a")

    @Test fun bootAndServerEditAreIdempotent() {
        val mirror = NativeMirrorModel(store, io, CoroutineScope(io))
        mirror.load(SettingsMirror.Snapshot())
        assertEquals(0, shell.writes)
        mirror.load(server)
        mirror.load(server)
        assertEquals(1, shell.writes)
        assertEquals("upload", mirror.document?.get("mode"))
        mirror.saveServer(server.copy(username = ""))
        assertEquals("", mirror.string("webdav", "user"))
        assertEquals(1L, (mirror.document?.get("upload") as Map<*, *>)["recheck_id"])
        mirror.saveServer(SettingsMirror.Snapshot())
        assertFalse(mirror.bool("scan", "enabled"))
        assertEquals("read_only", mirror.document?.get("mode"))
        mirror.close()
    }

    @Test fun pauseSurvivesUnrelatedSettingAndRestoreEditorRereadsLatestFile() {
        val mirror = NativeMirrorModel(store, io, CoroutineScope(io))
        mirror.load(server.copy(backupEnabled = false))
        mirror.sync(server.copy(wifiOnly = false))
        assertEquals("read_only", mirror.document?.get("mode"))
        val restore = RestoreModel(store, io, CoroutineScope(io))
        restore.load()
        restore.onEnabledChange(true)
        restore.onModeChange(1)
        assertFalse(restore.canSave)
        restore.onAllowAlbumChange(true)
        assertTrue(restore.canSave)
        mirror.saveAlbumScope(listOf("DCIM/Camera"))
        restore.save()
        mirror.load(server)
        assertEquals("restore_dcim", mirror.document?.get("mode"))
        assertEquals(listOf("DCIM/Camera"), (mirror.document?.get("scan") as Map<*, *>)["albums"])
        mirror.sync(server, backupChanged = true)
        assertEquals("restore_dcim", mirror.document?.get("mode"))
        restore.onEnabledChange(false)
        restore.save()
        assertEquals("upload", restore.modeAfterSave)
        restore.close()
        mirror.close()
    }

    @Test fun invalidOrMissingConfigDoesNotStartRestore() {
        val restore = RestoreModel(store, io, CoroutineScope(io))
        restore.load()
        restore.onEnabledChange(true)
        assertTrue(restore.needsServer)
        restore.save()
        shell.file = "{"
        restore.load()
        assertTrue(restore.phase is RestoreModel.Phase.Unavailable)
        assertEquals(0, shell.writes)
        restore.close()
    }
}
