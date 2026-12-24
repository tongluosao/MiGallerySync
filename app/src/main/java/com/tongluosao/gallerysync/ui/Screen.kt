package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.R

/**
 * 设置页的每一屏。
 *
 * <p>层级按"首页四块 → 二级页 → 调试页"收拢：[parent] 为 null 的是能被底部导航直达的三屏，
 * 其余都必须从 [parent] 进来，返回就回上一级。[settings] 非空表示这屏的正文由
 * [SettingsPage] 的数据渲染（纯 JVM 可测）。
 *
 * <p>注意 [NATIVE_SLIM] 的父级是 [HOME] 而不是 [ADVANCED]：它讲的是"按相册恢复原图"，
 * 属于空间优化里用户真正会做的事；放在高级页里会变成只有排障时才找得到。
 */
internal enum class Screen(val title: Int, val parent: Screen? = null, val settings: SettingsPage? = null) {
    HOME(R.string.app_name),
    TRANSFERS(R.string.tab_upload_download),
    SLIM(R.string.tab_slim),
    SERVER(R.string.page_server, HOME, SettingsPage.SERVER),
    SYNC(R.string.page_sync, HOME, SettingsPage.SYNC),
    SPACE(R.string.page_space, HOME, SettingsPage.SPACE),
    ALBUMS(R.string.page_albums, HOME),
    RESTORE(R.string.restore_card_title, HOME),
    NATIVE_SLIM(R.string.native_slim_title, HOME),
    ADVANCED(R.string.page_advanced, HOME),
    ENGINE(R.string.engine_cfg_title, ADVANCED),
    DIAGNOSTICS(R.string.page_diagnostics, ADVANCED),
    QUEUE(R.string.native_dl_title, ADVANCED),
    MAINTENANCE(R.string.page_maintenance, ADVANCED, SettingsPage.MAINTENANCE),
    TRANSFER_QUEUE(R.string.native_dl_title, TRANSFERS);

    /**
     * 是否需要轮询引擎状态。
     *
     * <p>[ADVANCED] 也在内：它第一屏就是引擎运行状态与能力矩阵，不轮询会显示"未启动"。
     * [NATIVE_SLIM] 与 [QUEUE] 同理，它们本来就是状态页。
     */
    val observesEngine: Boolean
        get() = when (this) {
            HOME, TRANSFERS, RESTORE, ADVANCED, MAINTENANCE, DIAGNOSTICS, NATIVE_SLIM, QUEUE, TRANSFER_QUEUE -> true
            else -> false
        }
}
