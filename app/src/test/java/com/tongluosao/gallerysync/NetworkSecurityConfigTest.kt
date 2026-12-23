package com.tongluosao.gallerysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * F1 回归门：模块 App 的状态探测走平台 HTTP 栈访问 http://127.0.0.1，targetSdk 36
 * 默认禁止明文，必须有 network-security-config 给 loopback 开例外，否则真机上
 * /status 永远 connect_failed、进度页与能力矩阵永远降级。
 *
 * <p>这类"清单 + 资源"的约束在 JVM 单测里没法跑真机策略，只能把声明钉住：
 * 清单必须引用配置、配置必须默认禁止明文且只放行 127.0.0.1 / localhost。
 */
class NetworkSecurityConfigTest {
    @Test
    fun credentialsAndMediaIndexesStayOnThisDevice() {
        val manifest = projectFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        val rules = projectFile("src/main/res/xml/data_extraction_rules.xml").readText()
        val legacy = projectFile("src/main/res/xml/backup_rules.xml").readText()
        for (scope in listOf("cloud-backup", "device-transfer", "full-backup-content")) {
            val xml = if (scope == "full-backup-content") legacy else rules
            val segment = xml.substringAfter("<$scope>").substringBefore("</$scope>")
            for (domain in listOf("file", "database", "sharedpref", "root", "external")) {
                assertTrue(segment.contains("<exclude domain=\"$domain\" path=\".\""))
            }
        }
    }

    @Test
    fun manifestReferencesNetworkSecurityConfig() {
        val manifest = projectFile("src/main/AndroidManifest.xml").readText()
        assertTrue(
            manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\"")
        )
        // 不允许用 usesCleartextTraffic 大面积放开：那会把外部 http 一起放行。
        assertFalse(manifest.contains("android:usesCleartextTraffic=\"true\""))
    }

    @Test
    fun configDeniesCleartextByDefault() {
        val config = networkSecurityConfig()
        assertTrue(config.contains("<base-config cleartextTrafficPermitted=\"false\""))
    }

    @Test
    fun configAllowsOnlyLoopback() {
        val config = networkSecurityConfig()
        assertTrue(config.contains("<domain-config cleartextTrafficPermitted=\"true\">"))
        assertTrue(config.contains("<domain includeSubdomains=\"false\">127.0.0.1</domain>"))
        assertTrue(config.contains("<domain includeSubdomains=\"false\">localhost</domain>"))
        // 只允许这两个域名：多一个 <domain> 就等于多放开一个明文出口。
        assertEquals(2, Regex("<domain\\s").findAll(config).count())
    }

    private fun networkSecurityConfig(): String =
        projectFile("src/main/res/xml/network_security_config.xml").readText()

    /** 测试工作目录在 Gradle 下随模块走（app/app），显式向上兜几层以防从根目录跑 */
    private fun projectFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            val current = dir ?: return@repeat
            val candidate = File(current, relative)
            if (candidate.isFile) return candidate
            dir = current.parentFile
        }
        throw AssertionError("找不到 $relative（user.dir=${System.getProperty("user.dir")}）")
    }
}
