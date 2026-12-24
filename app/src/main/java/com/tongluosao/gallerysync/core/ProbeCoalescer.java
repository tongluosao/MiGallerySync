package com.tongluosao.gallerysync.core;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.FutureTask;

/**
 * 同一个远端目录上**正在飞的那次探测**的登记表，用来把并发探测合并成一次。
 *
 * <p>为什么需要它（真机 2026-12，平板 824d7c6a）：相册一次交下来的项基本都在同一两个目录里
 * （{@code remote_layout=year_month} 时一个月一个目录，一次备份上千项）。每一项都各自
 * 排队等一次 PROPFIND，于是"同一条目录被问了上千遍"—— 探测池那一路线程一直有活干，
 * 而它每一次答的都是同一个答案（目录名单）。{@link UploadQueue#mRemoteNames} 的目录缓存
 * 只对**已经拿到的**答案生效，管不了"几十路同时都在问同一个目录、谁都还没拿到"这段窗口。
 *
 * <p>有了这张表，第二个来的调用者直接 {@code get()} 同一份 {@link FutureTask}：
 * 一次往返、一份结果、几十项共用。而且它天然把"排队长度"压了下来 —— 队列里排的是目录，
 * 不再是项。
 *
 * <p><b>不是线程安全的</b>：调用方必须持 {@code UploadQueue.mProbeLock}
 * （与 {@link InflightRegistry} 的约定一致：把锁留给调用方，登记表本身只做纯记账）。
 */
public final class ProbeCoalescer {

    /** Only a directory listing can be shared. A direct fallback describes the owner alone. */
    static RemoteStat resolve(boolean owner, RemoteStat result, Map<String, Long> listing, String name) {
        if (owner || result == null) return result;
        return listing == null ? null : RemoteStat.of(listing, name);
    }

    /** 目录 → 正在飞的那次探测 */
    private final Map<String, FutureTask<RemoteStat>> mByDir = new HashMap<>();

    /**
     * 这个目录上正在飞的探测；没有就返回 null。
     *
     * <p>已经结束（或已被取消）的任务顺手摘掉：复用一份"不会再产生结果"的任务，
     * 拿到的是 {@code CancellationException} —— 那会被判成"问不出来"，
     * 白白让这一项零字节 fail-closed 一档，而新起一次探测本可以答上来。
     */
    public FutureTask<RemoteStat> existing(String dir) {
        if (dir == null) {
            return null;
        }
        FutureTask<RemoteStat> task = mByDir.get(dir);
        if (task == null) {
            return null;
        }
        if (task.isDone()) {
            mByDir.remove(dir);
            return null;
        }
        return task;
    }

    /** 登记一次新的探测。调用方必须紧接着把它丢进执行器（否则别人会等一个永远不跑的任务） */
    public void register(String dir, FutureTask<RemoteStat> task) {
        if (dir == null || task == null) {
            return;
        }
        mByDir.put(dir, task);
    }

    /**
     * 某次探测收工（成功、失败、被取消、或者提交时就被执行器拒了）。
     *
     * <p>只删**同一个任务**：同一个目录可能已经换了新的一次探测在飞（上一次超时被取消之后
     * 又来了新的项），把别人的登记删掉会让第三个调用者再起一次 —— 每次多一次往返，不会错。
     * 但反过来"删错了"也只是浪费一次探测，不会把结果张冠李戴。
     */
    public void finish(String dir, FutureTask<RemoteStat> task) {
        if (dir == null) {
            return;
        }
        if (mByDir.get(dir) == task) {
            mByDir.remove(dir);
        }
    }

    /** 当前有几个目录的探测在飞（诊断用） */
    public int size() {
        return mByDir.size();
    }

    /** 停机换代时清空：残留的登记会让新一代的项等一个属于上一代的探测 */
    public void clear() {
        mByDir.clear();
    }
}
