package com.tongluosao.gallerysync.core

import java.util.concurrent.TimeUnit

/**
 * 自检每一步的超时。su → nsenter → sh 这条链上任何一层卡住都必须尽快给出结论：
 * 5 s 足够跑完 id/ls/写读探测，又短到用户不会以为界面死了。
 */
private const val STEP_TIMEOUT_MS = 5_000L

/** 整轮自检的预算：前面几步各耗尽 5 s 后，后面的项直接报"超时未执行"，不再逐个等满 */
private const val TOTAL_BUDGET_MS = 20_000L

/**
 * root 通道自检：把"读配置 / 写文件"拆成几步分别跑一遍，每一步都留下退出码与原始输出。
 *
 * <p>为什么需要它：设置页的开关拨了却没落盘时，用户只能看到"点了没反应"。
 * 根因可能是 su 被拒、脚本某一步失败、或目录属主不对——这三者在界面上一模一样，
 * 但在退出码上完全不同。自检只在用户主动点"开始自检"时执行，平时不碰系统。
 *
 * <p>不写 config.json：只往引擎目录里建一个 {@code .root_probe} 再删掉，
 * 所以自检本身不会改变引擎行为。
 *
 * <p>每算出一行就通过 [run] 的 {@code onLine} 回调交出去，UI 可以边跑边渲染；
 * 任何一步抛异常都只会变成一行"异常/超时"，不会让整轮自检停在半路。
 */
class RootSelfCheck(
    private val shell: RootShell = SuRootShell(timeoutMs = STEP_TIMEOUT_MS),
    store: NativeConfigStore? = null,
    private val configPath: String = NativeConfigScript.CONFIG_PATH,
    private val totalBudgetMs: Long = TOTAL_BUDGET_MS
) {

    /** 默认复用同一个 shell（连带 nsenter 探测结果），避免自检里再起一套 su 状态 */
    private val configStore: NativeConfigStore = store ?: NativeConfigStore(shell = shell, path = configPath)

    /** 一行结论：label 是"哪一步"，value 是"看到了什么"（不含任何账号口令） */
    data class Line(val label: String, val value: String)

    /**
     * 顺序跑完全部自检项；每得到一行立刻回调 [onLine]，最后返回完整列表。
     *
     * <p>回调发生在调用线程上（UI 由调用方切到主线程消费），不要在回调里做阻塞 IO。
     */
    fun run(onLine: (Line) -> Unit = {}): List<Line> {
        val lines = ArrayList<Line>(STEP_COUNT)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs)
        fun emit(line: Line) {
            lines += line
            onLine(line)
        }
        fun step(label: String, body: () -> Line) {
            if (totalBudgetMs <= 0L || System.nanoTime() >= deadline) {
                emit(Line(label, "超时：整轮自检预算 " + (totalBudgetMs / 1000) + " s 已用完，本项未执行"))
                return
            }
            emit(
                try {
                    body()
                } catch (failure: Exception) {
                    // 每一项都要有明确结论：意外异常也只占一行，不中断后面的检查
                    Line(label, "异常：" + (failure.message ?: failure.javaClass.simpleName))
                }
            )
        }
        step(ID) { identity() }
        step(NAMESPACE) { namespace() }
        step(READ) { readConfig() }
        step(LIST) { listing() }
        step(WRITE) { probeWrite() }
        return lines
    }

    /** root 是否可用：su 不可用会抛异常，这里翻译成一句人话而不是堆栈 */
    private fun identity(): Line {
        val result = try {
            shell.exec("id")
        } catch (unavailable: RootUnavailableException) {
            return Line(ID, unavailableText(unavailable))
        }
        if (!result.ok) return Line(ID, "失败：exit=" + result.exitCode)
        val first = result.output.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: ""
        return Line(ID, first.ifEmpty { "exit=0（无输出）" })
    }

    /**
     * 本进程命名空间里能不能看见相册的数据目录。
     *
     * <p>看不见 = 这台机器把别的 App 的 data 目录摘掉了（H4 上的 HyperOS 就是），
     * 这时所有脚本必须先 {@code nsenter -t 1 -m} 才能落到真实路径；
     * 看得见 = 老系统，直接跑。自检把这条结论摆出来，省得下次再从"写不进去"倒推。
     */
    private fun namespace(): Line {
        val dir = configPath.substringBeforeLast('/')
        val result = try {
            shell.execRaw("if [ -d '" + dir + "' ]; then echo " + VISIBLE_MARK + "; else echo " + HIDDEN_MARK + "; fi")
        } catch (unavailable: RootUnavailableException) {
            return Line(NAMESPACE, unavailableText(unavailable))
        }
        return when {
            result.output.contains(VISIBLE_MARK) -> Line(NAMESPACE, "可见（脚本直接访问）")
            result.output.contains(HIDDEN_MARK) ->
                Line(NAMESPACE, "被隐藏（脚本先 nsenter -t 1 -m 再访问）")
            else -> Line(NAMESPACE, "无法判断：exit=" + result.exitCode + " " + result.output.trim().take(MAX_LIST_CHARS))
        }
    }

    /** 读 config.json：三种结果分开报，Missing 不是错误 */
    private fun readConfig(): Line = when (val read = configStore.read()) {
        is NativeConfigStore.Read.Present -> Line(READ, "可读：" + read.document.size + " 个顶层键")
        NativeConfigStore.Read.Missing -> Line(READ, "文件不存在（引擎按默认 read_only 跑）")
        is NativeConfigStore.Read.Unavailable ->
            Line(READ, if (read.reason == ROOT_TIMEOUT) TIMEOUT_TEXT else "读不到：" + read.reason)
    }

    /** 目录里现在有什么、属主对不对：属主不是相册 uid 时引擎自己读不到 */
    private fun listing(): Line {
        val dir = configPath.substringBeforeLast('/')
        val result = try {
            shell.exec("ls -ld '" + dir + "' '" + configPath + "' 2>&1")
        } catch (unavailable: RootUnavailableException) {
            return Line(LIST, unavailableText(unavailable))
        }
        val text = result.output.trim().replace("\n", " / ")
        return Line(LIST, if (text.isEmpty()) "exit=" + result.exitCode else text.take(MAX_LIST_CHARS))
    }

    /** 真正动一次盘：建探测文件 → 读回来 → 删掉。写不进去时这条是唯一证据 */
    private fun probeWrite(): Line {
        val dir = configPath.substringBeforeLast('/')
        val probe = dir + "/.root_probe"
        val script = "printf mgs > '" + probe + "' && chmod 0640 '" + probe + "' && " +
            "cat '" + probe + "' && rm -f '" + probe + "'"
        val result = try {
            shell.exec(script)
        } catch (unavailable: RootUnavailableException) {
            return Line(WRITE, unavailableText(unavailable))
        }
        if (!result.ok) return Line(WRITE, "写入失败：exit=" + result.exitCode)
        val echoed = result.output.trim() == PROBE_TEXT
        return Line(WRITE, if (echoed) "写入成功（探测文件已删除）" else "退出码 0 但读回内容不符：" + result.output.trim().take(MAX_LIST_CHARS))
    }

    /** 超时要和"没有 root"分开说：等价命令手工能跑通时，用户需要知道是 su 卡住而不是 root 掉了 */
    private fun unavailableText(unavailable: RootUnavailableException): String =
        if (unavailable.message == ROOT_TIMEOUT) TIMEOUT_TEXT else "不可用：" + (unavailable.message ?: UNKNOWN)

    private companion object {

        const val STEP_COUNT = 5

        const val ID = "root 通道"

        const val NAMESPACE = "数据目录命名空间"

        const val VISIBLE_MARK = "__mgs_ns_visible__"

        const val HIDDEN_MARK = "__mgs_ns_hidden__"

        const val READ = "config.json 读取"

        const val LIST = "目录与属主"

        const val WRITE = "目录写入"

        const val UNKNOWN = "未知"

        const val PROBE_TEXT = "mgs"

        const val TIMEOUT_TEXT = "超时：su 未在限定时间内返回"

        const val MAX_LIST_CHARS = 160
    }
}
