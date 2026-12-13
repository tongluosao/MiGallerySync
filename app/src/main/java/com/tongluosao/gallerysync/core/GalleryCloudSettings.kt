package com.tongluosao.gallerysync.core

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * P1d：零 Hook 地把用户送到"小米相册的云同步设置"。
 *
 * <p>这里不碰相册的数据库、不注册任何 hook、也不广播 —— 只是打开一个本来就 exported
 * 的相册界面，让用户自己在小米的界面上关掉"自动同步"。模块能做的到此为止：
 * 云开关是相册自己的状态，替用户改既是篡改，换一个相册版本就会失效。
 *
 * <p>尝试顺序（H4 真机实测 S6 的结论，见 docs/OS-PARITY-PLAN.md §P1d）：
 * 1. 隐式 action {@code com.miui.gallery.cloud.provider.SYNC_SETTINGS}
 *    + {@code setPackage("com.miui.gallery")} —— 相册自己声明的入口，最稳，且不依赖类名；
 * 2. 显式 {@code com.miui.gallery.activity.CloudSettingsActivity} —— 实测可拉起；
 * 3. 显式 {@code com.miui.gallery.CloudSettingsActivity} —— 旧版本相册的类名差异；
 * 4. 显式 {@code com.miui.gallery.GallerySettingsActivity} —— 相册设置首页兜底，
 *    用户再点一次"云服务"。
 *
 * <p>全都打不开（相册改名、被冻结、未安装）时返回具体原因，UI 给手动路径，
 * 而不是一句"操作失败"。
 */
object GalleryCloudSettings {

    const val GALLERY_PACKAGE = "com.miui.gallery"

    /** 相册自己声明的"云同步设置"入口（隐式 action，仍然用 setPackage 钉死目标包） */
    const val ACTION_SYNC_SETTINGS = "com.miui.gallery.cloud.provider.SYNC_SETTINGS"

    /** 首选显式类：H4 实测可拉起 */
    const val CLOUD_SETTINGS_ACTIVITY = "com.miui.gallery.activity.CloudSettingsActivity"

    /** 旧版相册里的同名类（少了 .activity 包段） */
    const val LEGACY_CLOUD_SETTINGS_ACTIVITY = "com.miui.gallery.CloudSettingsActivity"

    /** 最后的兜底：相册设置首页 */
    const val GALLERY_SETTINGS_ACTIVITY = "com.miui.gallery.GallerySettingsActivity"

    /** 一次跳转的尝试顺序。纯数据，便于单测钉住顺序不会被打乱 */
    enum class Target {

        /** 隐式 action + setPackage */
        IMPLICIT_SYNC_SETTINGS,

        /** 显式 activity.CloudSettingsActivity */
        CLOUD_SETTINGS,

        /** 显式 CloudSettingsActivity（旧类名） */
        LEGACY_CLOUD_SETTINGS,

        /** 显式 GallerySettingsActivity（设置首页） */
        GALLERY_SETTINGS;

        /** 这一档是否算"已直达云同步设置"（而不是只到设置首页） */
        val cloudSettings: Boolean
            get() = this != GALLERY_SETTINGS
    }

    /** 打开的结果。UI 只用它选一句提示，不展示异常文本 */
    enum class Outcome {

        /** 直达云同步设置页 */
        OPENED_CLOUD,

        /** 只到了相册设置首页（CloudSettingsActivity 未必每个版本都有） */
        OPENED_GALLERY_SETTINGS,

        /** 相册没装/被冻结 */
        NOT_INSTALLED,

        /** 装是装了，但所有候选入口都打不开（改名或被裁剪） */
        FAILED;

        /** 是否已经"把用户送到了某个相册设置界面" */
        val reachedGallery: Boolean
            get() = this == OPENED_CLOUD || this == OPENED_GALLERY_SETTINGS
    }

    fun candidates(): List<Target> = Target.entries.toList()

    /**
     * 相册是否装着。
     *
     * <p>Android 11 起要有 [android.Manifest.permission.QUERY_ALL_PACKAGES] 或
     * manifest 里的 {@code <queries>} 才看得见别的包 —— 模块的 manifest 里声明了
     * {@code com.miui.gallery}，否则这里会恒返回 false，按钮永远提示"没装相册"。
     */
    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(GALLERY_PACKAGE, 0)
        true
    } catch (missing: PackageManager.NameNotFoundException) {
        false
    }

    /** 依次尝试，返回第一个真正打开的结果 */
    fun open(context: Context): Outcome {
        if (!isInstalled(context)) return Outcome.NOT_INSTALLED
        for (target in candidates()) {
            if (launch(context, target)) {
                return if (target.cloudSettings) Outcome.OPENED_CLOUD else Outcome.OPENED_GALLERY_SETTINGS
            }
            Logger.w("event=gallery_cloud_settings_missing target=" + target.name)
        }
        return Outcome.FAILED
    }

    private fun intentFor(target: Target): Intent {
        val intent = when (target) {
            Target.IMPLICIT_SYNC_SETTINGS -> Intent(ACTION_SYNC_SETTINGS)
            Target.CLOUD_SETTINGS -> Intent().setComponent(
                ComponentName(GALLERY_PACKAGE, CLOUD_SETTINGS_ACTIVITY)
            )
            Target.LEGACY_CLOUD_SETTINGS -> Intent().setComponent(
                ComponentName(GALLERY_PACKAGE, LEGACY_CLOUD_SETTINGS_ACTIVITY)
            )
            Target.GALLERY_SETTINGS -> Intent().setComponent(
                ComponentName(GALLERY_PACKAGE, GALLERY_SETTINGS_ACTIVITY)
            )
        }
        // setPackage 把隐式 action 的解析范围钉死在相册这一个包上：
        // 即使别的 App 声明了同名 action，也不会被打开
        intent.setPackage(GALLERY_PACKAGE)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent
    }

    /**
     * 捕获 Throwable 而不是只捕 ActivityNotFoundException：MIUI 上还有
     * SecurityException（应用锁/权限策略拦下）与各种 IllegalStateException，
     * 这里的目标是"永远不要把用户点按钮变成崩溃"。
     */
    private fun launch(context: Context, target: Target): Boolean = try {
        context.startActivity(intentFor(target))
        true
    } catch (missing: ActivityNotFoundException) {
        false
    } catch (denied: SecurityException) {
        false
    } catch (unexpected: Throwable) {
        Logger.w("event=gallery_cloud_settings_failed target=" + target.name, unexpected)
        false
    }
}
