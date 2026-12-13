package com.tongluosao.gallerysync.core;

import org.junit.Test;

import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * 文件名时间解析：截屏与无 EXIF 图片的<b>主要</b>时间线索。
 *
 * <p>真机审计：2872 个镜像文件里 2717 个能从名字解出时间，而 EXIF 只有 1724 个 —— 所以这条
 * 规则必须既宽松到认得各家命名，又严格到不从 mmexport/微信图片 里"猜"时间。
 */
public class FilenameTimeParserTest {

    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");

    @Test public void androidScreenshotNamesAreParsedAsLocalTime() {
        Long ms = FilenameTimeParser.parse("Screenshot_20240102_123456.png", SHANGHAI);
        assertNotNull(ms);
        assertEquals(1704170096000L, ms.longValue());
    }

    @Test public void miuiDashScreenshotKeepsMilliseconds() {
        Long withMillis = FilenameTimeParser.parse(
                "Screenshot_2024-01-02-12-34-56-789_com.miui.home.png", SHANGHAI);
        Long without = FilenameTimeParser.parse(
                "Screenshot_2024-01-02-12-34-56_com.miui.home.png", SHANGHAI);
        assertNotNull(withMillis);
        assertNotNull(without);
        assertEquals(789L, withMillis - without);
    }

    @Test public void cameraNamesAreRecognised() {
        assertNotNull(FilenameTimeParser.parse("IMG_20240102_123456.jpg", SHANGHAI));
        assertNotNull(FilenameTimeParser.parse("VID_20240102_123456.mp4", SHANGHAI));
        // PXL 把毫秒直接接在秒后面（9 位数字）
        Long pixel = FilenameTimeParser.parse("PXL_20240102_123456789.jpg", SHANGHAI);
        assertEquals(789L, pixel % 1000L);
    }

    @Test public void screenRecorderNamesUseTheDashForm() {
        assertNotNull(FilenameTimeParser.parse(
                "Screenrecorder-2024-01-02-12-34-56-123.mp4", SHANGHAI));
    }

    @Test public void thirteenDigitEpochIsAbsoluteUtc() {
        // 1704170096000 本身就是 UTC 毫秒：换一个时区也必须得到同一个时刻
        Long shanghai = FilenameTimeParser.parse("1704170096000.jpg", SHANGHAI);
        Long utc = FilenameTimeParser.parse("1704170096000.jpg", TimeZone.getTimeZone("UTC"));
        assertNotNull(shanghai);
        assertEquals(shanghai, utc);
        assertEquals(1704170096000L, shanghai.longValue());
    }

    @Test public void exportPrefixesAreNeverGuessed() {
        assertNull(FilenameTimeParser.parse("mmexport1704170096000.jpg", SHANGHAI));
        assertNull(FilenameTimeParser.parse("微信图片_20240102123456.jpg", SHANGHAI));
        assertNull(FilenameTimeParser.parse("wx_camera_1704170096000.jpg", SHANGHAI));
    }

    @Test public void ordinaryNamesAndBadDatesReturnNull() {
        assertNull(FilenameTimeParser.parse("IMG_0001.jpg", SHANGHAI));
        assertNull(FilenameTimeParser.parse("photo.jpg", SHANGHAI));
        assertNull(FilenameTimeParser.parse("Screenshot_29991231_235959.png", SHANGHAI));
        // 2 月 30 日：格式对、日期不存在 → 不能滚到 3 月
        assertNull(FilenameTimeParser.parse("Screenshot_20240230_120000.png", SHANGHAI));
        assertNull(FilenameTimeParser.parse(null, SHANGHAI));
        assertNull(FilenameTimeParser.parse("", SHANGHAI));
    }

    @Test public void foldersInThePathAreIgnored() {
        Long ms = FilenameTimeParser.parse(
                "/storage/emulated/0/DCIM/Screenshots/Screenshot_20240102_123456.png", SHANGHAI);
        assertEquals(1704170096000L, ms.longValue());
    }
}
