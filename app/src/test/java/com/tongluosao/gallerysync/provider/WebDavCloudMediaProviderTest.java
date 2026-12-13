package com.tongluosao.gallerysync.provider;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.tongluosao.gallerysync.provider.WebDavCloudMediaProvider.Album;
import com.tongluosao.gallerysync.provider.WebDavCloudMediaProvider.Catalog;
import com.tongluosao.gallerysync.provider.WebDavCloudMediaProvider.Entry;
import com.tongluosao.gallerysync.provider.WebDavCloudMediaProvider.Page;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * P2.9 {@code WebDavCloudMediaProvider} 的目录逻辑。
 *
 * <p>只钉 {@link Catalog}：它是纯 Java（不引用任何 Android 类型），索引解析、id 生成、
 * MIME 推断、相册聚合、排序分页全在这里。Android 适配层（游标/文件描述符）必须上真机才能验证，
 * 单测不假装能覆盖。
 *
 * <p>重点边界都是"Picker 会拿异常当契约违规"的那几条：token 非法要从头来、页码越界要空页、
 * 坏索引行要跳过而不是整份丢掉。
 */
public class WebDavCloudMediaProviderTest {

    private static final String SHA1_A = "0123456789abcdef0123456789abcdef01234567";
    private static final String SHA1_B = "89abcdef0123456789abcdef0123456789abcdef";

    private static String line(String path, long size, long date, String sha1, String rowId, String local) {
        return path + "\t" + size + "\t" + date + "\t" + sha1 + "\t" + rowId + "\t" + local;
    }

    private static Entry entry(String id, String path, long date) {
        return new Entry(id, path, Catalog.mimeTypeForPath(path), date, 1024L, 0, 0, 0L, null,
                Catalog.albumIdForPath(path), false);
    }

    // ------------------------------------------------------------------
    // 索引解析
    // ------------------------------------------------------------------

    @Test public void parsesAFullRow() {
        List<Entry> entries = Catalog.parseIndex(Collections.singletonList(
                line("DCIM/Camera/IMG_0001.jpg", 12345L, 1716000000000L, SHA1_A, "42",
                        "/storage/emulated/0/DCIM/Camera/IMG_0001.jpg")));
        assertEquals(1, entries.size());
        Entry entry = entries.get(0);
        assertEquals("row:42", entry.id);
        assertEquals("DCIM/Camera/IMG_0001.jpg", entry.remotePath);
        assertEquals("image/jpeg", entry.mimeType);
        assertEquals(1716000000000L, entry.dateTakenMillis);
        assertEquals(12345L, entry.sizeBytes);
        assertEquals("/storage/emulated/0/DCIM/Camera/IMG_0001.jpg", entry.localPath);
        assertEquals("DCIM/Camera", entry.albumId);
        assertFalse(entry.demo);
    }

    @Test public void remoteOnlyRowKeepsNullLocalPath() {
        List<Entry> entries = Catalog.parseIndex(Collections.singletonList(
                line("DCIM/Camera/IMG_0002.jpg", 1L, 1L, SHA1_A, "43", "")));
        assertEquals(1, entries.size());
        assertNull("空 localPath 必须是 null，代表远端有、本地没有", entries.get(0).localPath);
    }

    @Test public void badLinesAreSkippedInsteadOfDroppingTheWholeIndex() {
        List<String> lines = Arrays.asList(
                "# 注释行",
                "",
                "   ",
                "只有一列",
                "a.jpg\t1",
                line("DCIM/Camera/b.jpg", 10L, 5L, SHA1_A, "1", ""),
                "DCIM/Camera/c.jpg\tnot-a-number\t5",
                line("", 10L, 5L, SHA1_A, "2", ""),
                line("DCIM/Camera/d.jpg", 20L, 6L, SHA1_B, "3", ""),
                null);
        List<Entry> entries = Catalog.parseIndex(lines);
        assertEquals("只有两行是合法的", 2, entries.size());
        assertEquals("row:1", entries.get(0).id);
        assertEquals("row:3", entries.get(1).id);
        assertNull(entries.get(1).localPath);
    }

    @Test public void duplicateIdsKeepsTheFirstRow() {
        List<String> lines = Arrays.asList(
                line("DCIM/Camera/a.jpg", 10L, 5L, SHA1_A, "7", ""),
                line("DCIM/Camera/other.jpg", 20L, 6L, SHA1_A, "7", ""));
        List<Entry> entries = Catalog.parseIndex(lines);
        assertEquals(1, entries.size());
        assertEquals("DCIM/Camera/a.jpg", entries.get(0).remotePath);
    }

    @Test public void indexSizeIsCapped() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < WebDavCloudMediaProvider.MAX_ENTRIES + 5; i++) {
            lines.add(line("DCIM/Camera/" + i + ".jpg", 1L, i, SHA1_A, String.valueOf(i), ""));
        }
        assertEquals(WebDavCloudMediaProvider.MAX_ENTRIES, Catalog.parseIndex(lines).size());
    }

    @Test public void emptyOrNullLinesGiveAnEmptyList() {
        assertTrue(Catalog.parseIndex(null).isEmpty());
        assertTrue(Catalog.parseIndex(Collections.<String>emptyList()).isEmpty());
    }

    // ------------------------------------------------------------------
    // id / MIME / 相册
    // ------------------------------------------------------------------

    @Test public void idPrefersRowNumberThenSha1ThenPath() {
        assertEquals("row:42", Catalog.mediaId("42", SHA1_A, "a.jpg"));
        // "-" 是相册的占位，不算真行号
        assertEquals("sha1:" + SHA1_A, Catalog.mediaId("-", SHA1_A, "a.jpg"));
        // 大写的 40 位 sha1 统一转小写：Picker 会把 id 持久化，大小写不同不能算两张图
        assertEquals("sha1:" + SHA1_B,
                Catalog.mediaId(null, SHA1_B.toUpperCase(java.util.Locale.ROOT), "a.jpg"));
        assertEquals("path:DCIM/a.jpg", Catalog.mediaId(null, null, "DCIM/a.jpg"));
        assertEquals("path:", Catalog.mediaId("", "", null));
    }

    @Test public void mimeTypesCoverTheFormatsTheModuleActuallyBacksUp() {
        assertEquals("image/jpeg", Catalog.mimeTypeForPath("a.jpg"));
        assertEquals("image/jpeg", Catalog.mimeTypeForPath("a.JPEG"));
        assertEquals("image/heic", Catalog.mimeTypeForPath("IMG_0001.HEIC"));
        assertEquals("image/png", Catalog.mimeTypeForPath("a.png"));
        assertEquals("image/webp", Catalog.mimeTypeForPath("a.webp"));
        assertEquals("video/mp4", Catalog.mimeTypeForPath("a.mp4"));
        assertEquals("video/quicktime", Catalog.mimeTypeForPath("a.MOV"));
        assertEquals("application/octet-stream", Catalog.mimeTypeForPath("a.unknown"));
        assertEquals("application/octet-stream", Catalog.mimeTypeForPath("noext"));
        assertEquals("application/octet-stream", Catalog.mimeTypeForPath(null));
    }

    @Test public void albumComesFromTheParentDirectory() {
        assertEquals("DCIM/Camera", Catalog.albumIdForPath("DCIM/Camera/a.jpg"));
        assertEquals("DCIM", Catalog.albumIdForPath("DCIM/a.jpg"));
        assertEquals("", Catalog.albumIdForPath("a.jpg"));
        assertEquals("", Catalog.albumIdForPath(null));
        assertEquals("DCIM/Camera", Catalog.albumIdForPath("DCIM\\Camera\\a.jpg"));
        assertEquals("WebDAV 根目录", Catalog.albumDisplayName(""));
        assertEquals("WebDAV 根目录", Catalog.albumDisplayName(null));
        assertEquals("Camera", Catalog.albumDisplayName("DCIM/Camera"));
        assertEquals("DCIM", Catalog.albumDisplayName("DCIM"));
    }

    @Test public void albumsAggregateAndUseTheNewestItemAsCover() {
        List<Entry> entries = Arrays.asList(
                entry("row:1", "DCIM/Camera/a.jpg", 100L),
                entry("row:2", "DCIM/Camera/b.jpg", 300L),
                entry("row:3", "DCIM/Screenshot/c.jpg", 200L));
        List<Album> albums = Catalog.albums(entries);
        assertEquals(2, albums.size());
        // 新的相册排前面（Camera 最新 300 > Screenshot 200）
        assertEquals("DCIM/Camera", albums.get(0).id);
        assertEquals("Camera", albums.get(0).displayName);
        assertEquals(2, albums.get(0).mediaCount);
        assertEquals("row:2", albums.get(0).coverId);
        assertEquals(300L, albums.get(0).dateTakenMillis);
        assertEquals("DCIM/Screenshot", albums.get(1).id);
        assertEquals(1, albums.get(1).mediaCount);
    }

    @Test public void albumsOfAnEmptyCatalogIsEmpty() {
        assertTrue(Catalog.albums(Collections.<Entry>emptyList()).isEmpty());
        assertTrue(Catalog.albums(null).isEmpty());
    }

    // ------------------------------------------------------------------
    // 排序与分页
    // ------------------------------------------------------------------

    @Test public void defaultSortIsNewestFirst() {
        List<Entry> entries = Arrays.asList(
                entry("row:1", "DCIM/a.jpg", 100L),
                entry("row:3", "DCIM/c.jpg", 300L),
                entry("row:2", "DCIM/b.jpg", 200L));
        Page page = Catalog.page(entries, null, -1, 10, null);
        assertEquals(3, page.entries.size());
        assertEquals("row:3", page.entries.get(0).id);
        assertEquals("row:1", page.entries.get(2).id);
        assertNull(page.nextPageToken);
    }

    @Test public void ascendingOrderIsAvailableForDebugging() {
        List<Entry> entries = Arrays.asList(
                entry("row:1", "DCIM/a.jpg", 100L),
                entry("row:3", "DCIM/c.jpg", 300L));
        Page page = Catalog.page(entries, null,
                WebDavCloudMediaProvider.SORT_ORDER_ASC_DATE_TAKEN, 10, null);
        assertEquals("row:1", page.entries.get(0).id);
    }

    @Test public void albumFilterIsExact() {
        List<Entry> entries = Arrays.asList(
                entry("row:1", "DCIM/Camera/a.jpg", 100L),
                entry("row:2", "DCIM/Screenshot/b.jpg", 200L));
        assertEquals(1, Catalog.page(entries, "DCIM/Camera", -1, 10, null).entries.size());
        assertEquals(2, Catalog.page(entries, "", -1, 10, null).entries.size());
        assertTrue(Catalog.page(entries, "不存在的相册", -1, 10, null).entries.isEmpty());
    }

    @Test public void paginationWalksForwardWithOffsets() {
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            entries.add(entry("row:" + i, "DCIM/a" + i + ".jpg", 100L + i));
        }
        Page first = Catalog.page(entries, null, -1, 2, null);
        assertEquals(2, first.entries.size());
        assertEquals("row:4", first.entries.get(0).id);
        assertEquals("2", first.nextPageToken);

        Page second = Catalog.page(entries, null, -1, 2, first.nextPageToken);
        assertEquals(2, second.entries.size());
        assertEquals("4", second.nextPageToken);

        Page third = Catalog.page(entries, null, -1, 2, second.nextPageToken);
        assertEquals(1, third.entries.size());
        assertNull("最后一页不能再给 token", third.nextPageToken);
    }

    @Test public void invalidOrOutOfRangeTokensAreForgiving() {
        List<Entry> entries = Collections.singletonList(entry("row:1", "DCIM/a.jpg", 1L));
        // token 不是数字：从头开始，不抛（Picker 会把异常当成整个云端库不可用）
        assertEquals(1, Catalog.page(entries, null, -1, 10, "not-a-number").entries.size());
        // 负偏移：从头开始
        assertEquals(1, Catalog.page(entries, null, -1, 10, "-5").entries.size());
        // 越过末尾：空页，没有下一页
        Page beyond = Catalog.page(entries, null, -1, 10, "99");
        assertTrue(beyond.entries.isEmpty());
        assertNull(beyond.nextPageToken);
    }

    @Test public void pageSizeIsClamped() {
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            entries.add(entry("row:" + i, "DCIM/a" + i + ".jpg", i));
        }
        // 0 当作"没给"，用默认页大小（此处 5 条不足一页）
        assertEquals(5, Catalog.page(entries, null, -1, 0, null).entries.size());
        assertEquals(1, Catalog.page(entries, null, -1, 1, null).entries.size());
        assertEquals(5, Catalog.page(entries, null, -1, Integer.MAX_VALUE, null).entries.size());
    }

    // ------------------------------------------------------------------
    // 演示项与合并
    // ------------------------------------------------------------------

    @Test public void demoEntryIsAlwaysThereAndIsARealJpeg() {
        List<Entry> demo = Catalog.demoEntries(1716000000000L);
        assertEquals(1, demo.size());
        Entry entry = demo.get(0);
        assertEquals(WebDavCloudMediaProvider.DEMO_ID, entry.id);
        assertEquals(WebDavCloudMediaProvider.DEMO_ALBUM_ID, entry.albumId);
        assertEquals("image/jpeg", entry.mimeType);
        assertTrue(entry.demo);
        byte[] bytes = Catalog.demoJpegBytes();
        assertEquals("演示图必须是能解码的 JPEG（SOI/EOI）",
                0xFF, bytes[0] & 0xFF);
        assertEquals(0xD8, bytes[1] & 0xFF);
        assertEquals(0xFF, bytes[bytes.length - 2] & 0xFF);
        assertEquals(0xD9, bytes[bytes.length - 1] & 0xFF);
        assertEquals(bytes.length, entry.sizeBytes);
    }

    @Test public void demoDateFallsBackWhenCallerPassesZero() {
        assertEquals(1L, Catalog.demoEntries(0L).get(0).dateTakenMillis);
        assertEquals(1L, Catalog.demoEntries(-1L).get(0).dateTakenMillis);
    }

    @Test public void mergeKeepsIndexedEntriesFirstAndNeverDuplicatesTheDemo() {
        Entry indexed = entry("row:1", "DCIM/Camera/a.jpg", 10L);
        List<Entry> merged = Catalog.merge(Collections.singletonList(indexed),
                Catalog.demoEntries(20L));
        assertEquals(2, merged.size());
        assertEquals("row:1", merged.get(0).id);
        assertEquals(WebDavCloudMediaProvider.DEMO_ID, merged.get(1).id);

        // 索引里恰好也有同一个演示 id：以索引为准，不重复
        Entry fake = entry(WebDavCloudMediaProvider.DEMO_ID, "演示/x.jpg", 30L);
        List<Entry> deduped = Catalog.merge(Collections.singletonList(fake),
                Catalog.demoEntries(20L));
        assertEquals(1, deduped.size());
        assertFalse(deduped.get(0).demo);
    }

    @Test public void findIsByIdOnly() {
        List<Entry> entries = Arrays.asList(
                entry("row:1", "DCIM/a.jpg", 1L),
                entry("sha1:" + SHA1_B, "DCIM/b.jpg", 2L));
        assertNotNull(Catalog.find(entries, "row:1"));
        assertNotNull(Catalog.find(entries, "sha1:" + SHA1_B));
        assertNull(Catalog.find(entries, "nope"));
        assertNull(Catalog.find(entries, null));
        assertNull(Catalog.find(null, "row:1"));
    }
}
