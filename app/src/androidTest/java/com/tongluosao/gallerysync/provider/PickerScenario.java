package com.tongluosao.gallerysync.provider;

import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.CloudMediaProviderContract;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class PickerScenario {
    public static void run(Context context, File source) throws Exception {
        File index = new File(source.getParentFile(), "picker.tsv");
        WebDavCloudMediaProvider provider = new WebDavCloudMediaProvider() {
            @Override File indexFile() { return index; }
        };
        ProviderInfo info = context.getPackageManager().resolveContentProvider(
                "com.tongluosao.gallerysync.cloudmedia", 0);
        if (info == null) throw new AssertionError("picker registration");
        provider.attachInfo(context, info);
        try (Cursor empty = provider.onQueryMedia(Bundle.EMPTY)) {
            if (empty.getCount() != 0) throw new AssertionError("unexpected demo media");
        }
        String row = "DCIM/Test/sample.jpg\t" + source.length() + "\t1609502400000\t\t42\t" + source;
        Files.write(index.toPath(), row.getBytes(StandardCharsets.UTF_8));
        try (Cursor media = provider.onQueryMedia(Bundle.EMPTY);
             Cursor albums = provider.onQueryAlbums(Bundle.EMPTY);
             Cursor deleted = provider.onQueryDeletedMedia(Bundle.EMPTY)) {
            if (!media.moveToFirst() || albums.getCount() != 1 || deleted.getCount() != 0 ||
                    !media.getExtras().containsKey(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID))
                throw new AssertionError("picker query");
            try (ParcelFileDescriptor fd = provider.onOpenMedia(media.getString(0), Bundle.EMPTY, null)) {
                if (fd.getStatSize() != source.length()) throw new AssertionError("picker size");
            }
        }
    }
}
