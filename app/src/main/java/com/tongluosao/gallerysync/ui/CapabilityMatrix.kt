package com.tongluosao.gallerysync.ui

import com.tongluosao.gallerysync.core.NativeEngineStatus

/**
 * 能力矩阵（纯函数）：把 /status 里散落在各处的开关归并成一张"这台机器现在能做什么"的表。
 *
 * <p>只从 /status 推导，不读配置文件：配置能写但引擎没起来时，能力仍然是"不可用" ——
 * 这正是矩阵要回答的问题（写进 config.json 不等于生效）。
 */
object CapabilityMatrix {

    /** 一项能力的状态。DRY_RUN 独立于 ON：演练和真写对用户是两件事 */
    enum class State {
        ON,
        DRY_RUN,
        OFF,
        READY,
        UNAVAILABLE,
        FAILED
    }

    enum class Key {
        STATUS_API,
        CONTROL,
        UPLOAD,
        DOWNLOAD,
        P1A,
        P1C,
        RESTORE,
        PATCH,
        WEBDAV
    }

    /**
     * 一行能力。[detail] 是短令牌（计数值、hooks 数、off_reason 之类），
     * 不含路径/URL/凭据 —— 与 /status 的隐私合同一致。
     */
    data class Row(val key: Key, val state: State, val detail: String? = null)

    fun rows(status: NativeEngineStatus?): List<Row> {
        if (status == null) {
            return Key.entries.map { Row(it, State.UNAVAILABLE) }
        }
        return listOf(
            Row(
                Key.STATUS_API,
                if (status.api >= 2) State.ON else State.READY,
                "api=" + status.api
            ),
            controlRow(status),
            Row(
                Key.UPLOAD,
                if (status.queue != null) State.ON else State.READY,
                status.queue?.let { "pending=" + (it.pending ?: 0) + " done=" + (it.done ?: 0) }
            ),
            downloadRow(status),
            p1aRow(status),
            p1cRow(status),
            restoreRow(status),
            Row(
                Key.PATCH,
                if (status.patch != null) State.READY else State.OFF,
                status.patch?.syncedCount?.let { "synced=" + it }
            ),
            Row(
                Key.WEBDAV,
                when {
                    status.webdav == null -> State.OFF
                    status.webdav.reachable == true -> State.ON
                    else -> State.FAILED
                },
                status.webdav?.lastError?.takeIf { it.isNotEmpty() }
            )
        )
    }

    /** /control 只在 v2 + 下载队列启用时可执行；其余情况是"接口在但没开关" */
    private fun controlRow(status: NativeEngineStatus): Row {
        val download = status.download
        val state = when {
            status.api < 2 -> State.UNAVAILABLE
            download == null -> State.UNAVAILABLE
            download.enabled == true -> State.ON
            else -> State.OFF
        }
        return Row(Key.CONTROL, state, if (download?.paused == true) "paused" else null)
    }

    private fun downloadRow(status: NativeEngineStatus): Row {
        val download = status.download ?: return Row(Key.DOWNLOAD, State.OFF)
        val detail = buildString {
            append("pending=").append(download.counters?.pending ?: 0)
            append(" active=").append(download.counters?.active ?: 0)
            append(" done=").append(download.counters?.done ?: 0)
        }
        return when {
            download.enabled != true -> Row(Key.DOWNLOAD, State.OFF, detail)
            download.dryRun == true -> Row(Key.DOWNLOAD, State.DRY_RUN, detail)
            else -> Row(Key.DOWNLOAD, State.ON, detail)
        }
    }

    private fun p1aRow(status: NativeEngineStatus): Row {
        val p1a = status.p1a ?: return Row(Key.P1A, State.OFF)
        val detail = buildString {
            append("hooks=").append(p1a.hooksInstalled ?: 0)
            append(" events=").append(p1a.events ?: 0)
            p1a.offReason?.takeIf { it.isNotEmpty() }?.let { append(" off=").append(it) }
        }
        return when {
            p1a.enabled != true -> Row(Key.P1A, State.OFF, detail)
            p1a.dryRun == true -> Row(Key.P1A, State.DRY_RUN, detail)
            else -> Row(Key.P1A, State.ON, detail)
        }
    }

    private fun p1cRow(status: NativeEngineStatus): Row {
        val p1c = status.p1c ?: return Row(Key.P1C, State.OFF)
        val detail = buildString {
            append("observed=").append(p1c.observed ?: 0)
            append(" planned=").append(p1c.planned ?: 0)
            p1c.offReason?.takeIf { it.isNotEmpty() }?.let { append(" off=").append(it) }
        }
        return when {
            p1c.enabled != true -> Row(Key.P1C, State.OFF, detail)
            // P1c 已经有真搬运器：trash.dry_run=false 时引擎会把远端文件 MOVE 进回收站
            // （只剩 SAFE_LOCK / bad_path 两道闸），此时再显示"演练"就是谎报。
            // dry_run 缺省（旧引擎没这个字段）时仍按演练算，宁可保守。
            p1c.dryRun == false -> Row(Key.P1C, State.ON, detail)
            else -> Row(Key.P1C, State.DRY_RUN, detail)
        }
    }

    private fun restoreRow(status: NativeEngineStatus): Row {
        val restore = status.restore ?: return Row(Key.RESTORE, State.OFF)
        val detail = buildString {
            append("count=").append(restore.count ?: 0)
            append(" skipped=").append(restore.skipped ?: 0)
            append(" conflicts=").append(restore.conflicts ?: 0)
        }
        return if (restore.dryRun == true) {
            Row(Key.RESTORE, State.DRY_RUN, detail)
        } else {
            Row(Key.RESTORE, State.ON, detail)
        }
    }
}
