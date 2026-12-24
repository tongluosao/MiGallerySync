package com.tongluosao.gallerysync.core;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.system.Os;

import java.io.File;
import java.util.Locale;

/** Camera apps may close a draft and then replace it after computational processing. */
final class CameraSaveGuard {
    private CameraSaveGuard() {}
    static final long QUIET_MS = 15_000L;

    static boolean capture(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.contains("/camera/") || lower.startsWith("camera/")) return true;
        if (!lower.contains("/dcim/") && !lower.startsWith("dcim/")) return false;
        String name = lower.substring(lower.lastIndexOf('/') + 1);
        return name.startsWith("img_") || name.startsWith("vid_") || name.startsWith("mvimg_");
    }

    static long delay(long now, long modified, long changed, boolean pending) {
        long last = Math.max(modified <= now ? modified : 0, changed <= now ? changed : 0);
        long remain = last > 0 ? Math.max(0, QUIET_MS - (now - last)) : 0;
        return pending ? Math.max(5_000L, remain) : remain;
    }

    static long remaining(ContentResolver resolver, File file) {
        if (!capture(file.getPath())) return 0;
        long changed = 0;
        try {
            changed = Os.stat(file.getPath()).st_ctime * 1000L;
        } catch (Exception ignored) { /* lastModified is still available */ }
        return delay(System.currentTimeMillis(), file.lastModified(), changed, pending(resolver, file));
    }

    @SuppressWarnings("deprecation")
    private static boolean pending(ContentResolver resolver, File file) {
        if (Build.VERSION.SDK_INT < 29 || resolver == null) return false;
        Uri uri = MediaStore.Files.getContentUri("external");
        String[] columns = {MediaStore.MediaColumns.IS_PENDING};
        String[] args = {file.getAbsolutePath()};
        String where = MediaStore.MediaColumns.DATA + " = ?";
        try {
            Bundle query = new Bundle();
            query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where);
            query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args);
            if (Build.VERSION.SDK_INT >= 30) {
                query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
            } else {
                uri = MediaStore.setIncludePending(uri);
            }
            try (Cursor rows = resolver.query(uri, columns, query, null)) {
                return rows != null && rows.moveToFirst() && rows.getInt(0) != 0;
            }
        } catch (RuntimeException denied) {
            // Providers can hide other apps' pending rows. Always keep the quiet period.
            return false;
        }
    }
}
