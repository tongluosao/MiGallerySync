package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.testing.FakeSharedPreferences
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

    @Test fun temporaryLoggingDoesNotStartBackupOrExtendOnReload() {
        val mirror = NativeMirrorModel(store, io, CoroutineScope(io))
        val until = System.currentTimeMillis() + 1800000L
        mirror.load()
        mirror.setVerboseUntil(0)
        assertEquals(0, shell.writes)
        mirror.setVerboseUntil(until)
        assertEquals(until, mirror.verboseUntil)
        assertEquals("read_only", mirror.document?.get("mode"))
        assertFalse(MediaBackupPolicy.enabled(mirror.document))
        mirror.saveServer(server)
        mirror.load(server)
        assertEquals(until, mirror.verboseUntil)
        assertFalse(MediaBackupPolicy.enabled(mirror.document))
        mirror.sync(server.copy(backupEnabled = true), backupChanged = true)
        mirror.setVerboseUntil(0)
        assertEquals(0L, mirror.verboseUntil)
        assertTrue(MediaBackupPolicy.enabled(mirror.document))
        mirror.close()
    }

    @Test fun bootAndServerEditAreIdempotent() {
        val mirror = NativeMirrorModel(store, io, CoroutineScope(io))
        mirror.load(SettingsMirror.Snapshot())
        assertEquals(0, shell.writes)
        mirror.load(server)
        mirror.load(server)
        assertEquals(1, shell.writes)
        assertEquals("read_only", mirror.document?.get("mode"))
        assertFalse(MediaBackupPolicy.enabled(mirror.document))
        mirror.saveServer(server.copy(username = ""))
        assertEquals("", mirror.string("webdav", "user"))
        assertEquals(1L, (mirror.document?.get("upload") as Map<*, *>)["recheck_id"])
        assertEquals("read_only", mirror.document?.get("mode"))
        mirror.sync(server.copy(backupEnabled = true), backupChanged = true)
        assertEquals("upload", mirror.document?.get("mode"))
        assertTrue(MediaBackupPolicy.enabled(mirror.document))
        assertFalse(mirror.bool("download", "enabled"))
        assertFalse(mirror.bool("trash", "watch"))
        assertFalse(mirror.bool("slim", "enabled"))
        assertFalse(mirror.bool("slim", "upload_preview"))
        assertFalse(mirror.bool("restore", "enabled"))
        assertFalse(mirror.bool("restore", "preview_only"))
        mirror.saveServer(SettingsMirror.Snapshot())
        assertFalse(mirror.bool("scan", "enabled"))
        assertEquals("read_only", mirror.document?.get("mode"))
        mirror.close()
    }

    @Test fun homeSwitchReadsBothPartsOfTheLegacyBackupPreference() {
        val prefs = FakeSharedPreferences().put("base_url", "https://dav.example")
        fun mode() = SettingsModel.MODE_VALUES[SettingsModel.backupModeIndex(prefs)]
        assertEquals("off", mode())
        prefs.put("backup_enabled", true)
        assertEquals("replace", mode())
        prefs.put("replace_mode", "mirror")
        assertEquals("mirror", mode())
        prefs.put("backup_enabled", false)
        assertEquals("off", mode())
        prefs.put("replace_mode", "off").put("backup_enabled", true)
        assertEquals("off", mode())
    }

    @Test fun pauseSurvivesUnrelatedSettingAndRestoreEditorRereadsLatestFile() {
        val mirror = NativeMirrorModel(store, io, CoroutineScope(io))
        mirror.load(server.copy(backupEnabled = false))
        mirror.sync(server.copy(wifiOnly = false, backupEnabled = true))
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
        mirror.sync(server.copy(backupEnabled = true), backupChanged = true)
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
