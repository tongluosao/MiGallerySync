package com.tongluosao.gallerysync.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ServerSafetyTest {
    @Test fun pathEditsKeepLoginOnlyOnSameOrigin() {
        val old = "https://dav.example/a"
        assertTrue(ServerSafety.sameServer(old, " https://DAV.example:443/b "))
        assertTrue(ServerSafety.sameServer("http://dav.example", "http://dav.example:80/dav"))
        for (url in listOf("", "https://", "http://dav.example", "https://dav.example:444/a",
            "https://dav.example.other", "https://dav.example@other", "https://other/a")) {
            assertFalse(url, ServerSafety.sameServer(old, url))
        }
    }

    @Test fun concurrentProbesOwnDistinctPathsAndPreserveLegacyFile() {
        val files = mutableSetOf("remote/.migallerysync_probe")
        ServerSafety.probe("remote", { path, _ ->
            assertTrue(files.add(path))
            ServerSafety.probe("remote", { next, _ -> assertTrue(files.add(next)) },
                { next -> assertTrue(files.remove(next)) })
            assertTrue(path in files)
        }, { path -> assertTrue(files.remove(path)) })
        assertEquals(setOf("remote/.migallerysync_probe"), files)
    }

    @Test fun failedPutDoesNotDeleteAnything() {
        assertThrows(IOException::class.java) {
            ServerSafety.probe("remote", { _, _ -> throw IOException("failed") }, { fail("DELETE") })
        }
    }
}
