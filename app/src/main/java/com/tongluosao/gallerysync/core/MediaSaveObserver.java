package com.tongluosao.gallerysync.core;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.MediaStore;

/** Debounced hint only. The host still chooses which pending media can be uploaded. */
final class MediaSaveObserver extends ContentObserver {
    private final ContentResolver resolver;
    private final HandlerThread thread;
    private final Handler handler;
    private final Runnable sync;
    private final Runnable fire = this::dispatch;
    private long first;
    private long last;
    private volatile boolean closed;

    private MediaSaveObserver(ContentResolver resolver, HandlerThread thread, Handler handler, Runnable sync) {
        super(handler);
        this.resolver = resolver;
        this.thread = thread;
        this.handler = handler;
        this.sync = sync;
    }

    static MediaSaveObserver start(Context context, Runnable sync) {
        if (context == null) return null;
        HandlerThread thread = new HandlerThread("MGS-media-save");
        MediaSaveObserver observer = null;
        try {
            thread.start();
            ContentResolver resolver = context.getContentResolver();
            observer = new MediaSaveObserver(resolver, thread, new Handler(thread.getLooper()), sync);
            resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer);
            resolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer);
            return observer;
        } catch (RuntimeException unavailable) {
            if (observer != null) observer.close();
            else thread.quitSafely();
            return null;
        }
    }

    @Override public void onChange(boolean selfChange) { onChange(selfChange, null); }

    @Override public void onChange(boolean selfChange, Uri uri) {
        if (closed || selfChange) return;
        long now = SystemClock.uptimeMillis();
        if (first == 0) first = now;
        handler.removeCallbacks(fire);
        handler.postAtTime(fire, nextSync(first, now, last));
    }

    static long nextSync(long first, long now, long last) {
        return Math.max(last + 5_000L, Math.min(first + 5_000L, now + 1_500L));
    }

    private void dispatch() {
        first = 0;
        last = SystemClock.uptimeMillis();
        if (closed) return;
        try { sync.run(); }
        catch (RuntimeException ignored) { /* The normal idle sync is still active. */ }
    }

    void close() {
        closed = true;
        handler.removeCallbacksAndMessages(null);
        try { resolver.unregisterContentObserver(this); }
        catch (RuntimeException ignored) { }
        thread.quitSafely();
    }
}
