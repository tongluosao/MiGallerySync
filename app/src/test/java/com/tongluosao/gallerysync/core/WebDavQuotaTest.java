package com.tongluosao.gallerysync.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Optional;

import org.junit.Test;

/**
 * RFC 4331 配额解析的纯逻辑测试。
 *
 * <p>覆盖的是真机上会遇到的形状：前缀由服务器决定（D: / d: / 无）、
 * 两个属性可能分在不同的 propstat、字段整个缺席、值非法、响应断流或干脆回一页 HTML。
 * 这些情况下解析都必须给出可预期的答案，且 {@code parse} 一次异常都不能抛。
 */
public class WebDavQuotaTest {

    @Test
    public void bothValuesInOnePropstatAreParsed() {
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<D:multistatus xmlns:D=\"DAV:\">"
                + "<D:response><D:href>/dav/</D:href><D:propstat><D:prop>"
                + "<D:quota-available-bytes>10737418240</D:quota-available-bytes>"
                + "<D:quota-used-bytes>1073741824</D:quota-used-bytes>"
                + "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
                + "</D:multistatus>";

        Optional<WebDavQuota.Quota> parsed = WebDavQuota.parse(xml);

        assertTrue(parsed.isPresent());
        assertEquals(10737418240L, parsed.get().availableBytes);
        assertEquals(1073741824L, parsed.get().usedBytes);
        assertEquals(11811160064L, parsed.get().totalBytes());
        assertTrue(parsed.get().hasAvailable());
        assertTrue(parsed.get().hasUsed());
    }

    @Test
    public void valuesSplitAcrossTwoPropstatsAreBothParsed() {
        // RFC 4918 允许服务器按属性分组回多个 propstat：可用在任何一段都不该丢
        String xml = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/</d:href>"
                + "<d:propstat><d:prop><d:quota-available-bytes>500</d:quota-available-bytes>"
                + "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>"
                + "<d:propstat><d:prop><d:quota-used-bytes>1500</d:quota-used-bytes>"
                + "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>"
                + "</d:response></d:multistatus>";

        WebDavQuota.Quota quota = WebDavQuota.parse(xml).orElseThrow(
                () -> new AssertionError("split propstat quota should parse"));

        assertEquals(500L, quota.availableBytes);
        assertEquals(1500L, quota.usedBytes);
        assertEquals(2000L, quota.totalBytes());
    }

    @Test
    public void prefixlessTagsAreAccepted() {
        // 有些服务器（或反向代理改写过的响应）会把前缀去掉，标签名本身仍是 DAV 属性
        String xml = "<multistatus xmlns=\"DAV:\"><response><propstat><prop>"
                + "<quota-available-bytes>  42  </quota-available-bytes>"
                + "<quota-used-bytes>8</quota-used-bytes>"
                + "</prop></propstat></response></multistatus>";

        WebDavQuota.Quota quota = WebDavQuota.parse(xml).orElseThrow(
                () -> new AssertionError("prefixless quota should parse"));

        assertEquals(42L, quota.availableBytes);
        assertEquals(8L, quota.usedBytes);
        assertEquals(50L, quota.totalBytes());
    }

    @Test
    public void missingUsedBytesLeavesTotalUnknown() {
        String xml = "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:propstat><D:prop>"
                + "<D:quota-available-bytes>1024</D:quota-available-bytes>"
                + "</D:prop></D:propstat></D:response></D:multistatus>";

        WebDavQuota.Quota quota = WebDavQuota.parse(xml).orElseThrow(
                () -> new AssertionError("available-only quota is still useful"));

        assertTrue(quota.hasAvailable());
        assertFalse(quota.hasUsed());
        assertEquals(1024L, quota.availableBytes);
        // 缺"已用"时不能把可用当总量，也不能算出一个假的总量
        assertEquals(-1L, quota.totalBytes());
    }

    @Test
    public void missingBothFieldsYieldsEmpty() {
        // 服务器答了 207，但只给了 getcontentlength：这台服务器不实现配额
        String xml = "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:propstat><D:prop>"
                + "<D:getcontentlength>123</D:getcontentlength>"
                + "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
                + "</D:multistatus>";

        assertFalse(WebDavQuota.parse(xml).isPresent());
    }

    @Test
    public void nonNumericValueIsTreatedAsMissingButOtherValueSurvives() {
        String xml = "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:propstat><D:prop>"
                + "<D:quota-available-bytes>not-a-number</D:quota-available-bytes>"
                + "<D:quota-used-bytes>77</D:quota-used-bytes>"
                + "</D:prop></D:propstat></D:response></D:multistatus>";

        WebDavQuota.Quota quota = WebDavQuota.parse(xml).orElseThrow(
                () -> new AssertionError("used-bytes alone should still parse"));

        assertFalse(quota.hasAvailable());
        assertEquals(-1L, quota.availableBytes);
        assertEquals(77L, quota.usedBytes);
        assertEquals(-1L, quota.totalBytes());
    }

    @Test
    public void negativeAndOverflowValuesAreRejected() {
        String negative = "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:propstat><D:prop>"
                + "<D:quota-available-bytes>-1</D:quota-available-bytes>"
                + "<D:quota-used-bytes>10</D:quota-used-bytes>"
                + "</D:prop></D:propstat></D:response></D:multistatus>";
        WebDavQuota.Quota quota = WebDavQuota.parse(negative).orElseThrow(
                () -> new AssertionError("used-bytes alone should still parse"));
        assertFalse(quota.hasAvailable());
        assertEquals(10L, quota.usedBytes);

        String tooBig = "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:propstat><D:prop>"
                + "<D:quota-available-bytes>999999999999999999999999</D:quota-available-bytes>"
                + "</D:prop></D:propstat></D:response></D:multistatus>";
        assertFalse(WebDavQuota.parse(tooBig).isPresent());
    }

    @Test
    public void invalidOrTruncatedXmlYieldsEmpty() {
        // 代理回了一页 HTML、响应被截断、或者干脆是空串：都不能抛，也都不该造出数字
        assertFalse(WebDavQuota.parse("<html><body>502 Bad Gateway</body></html>").isPresent());
        assertFalse(WebDavQuota.parse("<D:multistatus><D:response><D:propstat><D:prop>"
                + "<D:quota-available-bytes>4096").isPresent());
        assertFalse(WebDavQuota.parse("").isPresent());
        assertFalse(WebDavQuota.parse(null).isPresent());
    }

    @Test
    public void zeroBytesIsAKnownValueNotUnknown() {
        // 磁盘写满时可用就是 0，这个 0 必须照实显示，不能被当成"没问到"
        WebDavQuota.Quota quota = new WebDavQuota.Quota(0L, 2048L);

        assertTrue(quota.hasAvailable());
        assertEquals(2048L, quota.totalBytes());
    }

    @Test
    public void totalBytesOverflowIsReportedAsUnknown() {
        WebDavQuota.Quota quota = new WebDavQuota.Quota(Long.MAX_VALUE, 1L);

        assertEquals(-1L, quota.totalBytes());
    }

    @Test
    public void cacheTtlKeepsPropfindOffTheTwoHertzProgressClock() {
        // 进度页 2Hz 收帧、1Hz 走钟：缓存窗口至少一分钟，否则每次开页都是一串 PROPFIND
        assertTrue(WebDavQuota.CACHE_TTL_MS >= 60_000L);
    }
}
