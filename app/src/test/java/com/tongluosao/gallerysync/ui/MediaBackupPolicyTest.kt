package com.tongluosao.gallerysync.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaBackupPolicyTest {
    private val config = mapOf("mode" to "upload", "scan" to mapOf("enabled" to true),
        "webdav" to mapOf("url" to "https://example.org/dav"))

    @Test fun activeBackup() = assertTrue(MediaBackupPolicy.enabled(config))

    @Test fun pausedOrRestoring() {
        for (mode in listOf("read_only", "restore_test", "restore_dcim", ""))
            assertFalse(MediaBackupPolicy.enabled(config + ("mode" to mode)))
        assertFalse(MediaBackupPolicy.enabled(config + ("restore" to mapOf("enabled" to true))))
        assertFalse(MediaBackupPolicy.enabled(config + ("scan" to mapOf("enabled" to false))))
    }

    @Test fun incompleteOrMalformed() {
        assertFalse(MediaBackupPolicy.enabled(null))
        assertFalse(MediaBackupPolicy.enabled(config - "scan"))
        assertFalse(MediaBackupPolicy.enabled(config - "webdav"))
        assertFalse(MediaBackupPolicy.enabled(config + ("webdav" to mapOf("url" to "https://"))))
    }
}
