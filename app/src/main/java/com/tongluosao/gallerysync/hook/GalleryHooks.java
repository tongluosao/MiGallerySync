package com.tongluosao.gallerysync.hook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import com.tongluosao.gallerysync.core.Config;
import com.tongluosao.gallerysync.core.DownloadQueue;
import com.tongluosao.gallerysync.core.Logger;
import com.tongluosao.gallerysync.core.OriginalStore;
import com.tongluosao.gallerysync.core.ProgressProtocol;
import com.tongluosao.gallerysync.core.SyncMarker;
import com.tongluosao.gallerysync.core.TrashQueue;
import com.tongluosao.gallerysync.core.UploadProgressPublisher;
import com.tongluosao.gallerysync.core.UploadQueue;
import com.tongluosao.gallerysync.core.WebDavClient;
import com.tongluosao.gallerysync.hook.gallery.Profiles;

import io.github.libxposed.api.XposedInterface;

/**
 * 相册同步链路 Hook。
 *
 * <p>H1 {@code UpDownloadManager.invokeList}：同步任务入队口，所有原图/视频/缩略图上传都经过它，
 * 是替换模式的唯一切断位置（返回值在调用点被忽略，返回 0 不会破坏调用方逻辑）。
 *
 * <p>H2 {@code GallerySFSFileTransferManager.doUpload}：文件真正上行小米云的出口，
 * 用于观测兜底——替换模式生效后这里不应再被触发，一旦触发说明出现了未覆盖的旁路。
 *
 * <p>H3 {@code SyncStateInfo.getDirtyCount}：相册界面上"正在同步 N 个照片和视频"里那个 N。
 * 纯显示口径，不参与同步调度（调度用的是 {@code SyncStateUtil.getDirtyCount}）。
 */
public final class GalleryHooks {

    /** 模块自驱优化队列的默认并发路数；界面可覆盖，最终由 {@code SlimWorker} 夹到 1..4 */
    private static final int DEFAULT_SLIM_CONCURRENCY = 4;

    /**
     * 下面这些都是<b>新版（4.3.x）</b>的类名：旧版 3.6.2.10 把同名类放在
     * {@code com.miui.gallery.cloud.*} 下。真正的查找走 {@link #requireClass}：
     * 当前版本档案优先，档案缺失时才回落到这里 —— 手机上两者是同一个类，行为逐字不变。
     */
    private static final String CLS_UP_DOWNLOAD_MANAGER = "com.miui.gallery.cloud.UpDownloadManager";
    private static final String CLS_GALLERY_APP = "com.miui.gallery.GalleryApp";
    private static final String CLS_SFS_TRANSFER_MANAGER =
            "com.miui.gallery.cloud.e2ee.GallerySFSFileTransferManager";
    private static final String CLS_REQUEST_CLOUD_ITEM = "com.miui.gallery.data.remote.RequestCloudItem";
    private static final String CLS_UPLOAD_DESCRIPTOR = "cn.kuaipan.android.kss.upload.UploadDescriptorFile";
    private static final String CLS_UPLOAD_CONTROLLER =
            "com.miui.gallery.cloud.e2ee.CloudGalleryFileUploadControllerBase";
    private static final String CLS_PROGRESS_LISTENER =
            "cn.kuaipan.android.kss.transferclient.TransferProgressListener";
    private static final String CLS_SYNC_STATE_INFO =
            "com.miui.gallery.base.syncstate.SyncStateInfo";

    private final XposedInterface mXposed;
    private final ClassLoader mClassLoader;
    private final CloudItemReader mReader;
    private volatile UploadQueue mQueue;
    /** 下载队列；第一次上传见底时才建（开关关着也建，方便用户随时打开） */
    private volatile DownloadQueue mDownload;
    /**
     * 下载队列先于上传队列建时用的兜底发布器。
     *
     * <p>上传与下载共用一张进度页，正常情况下下载直接挂 {@link UploadQueue#publisher()}。
     * 但下载队列是相册自己的原生下载事件唤起时建的，完全可能早于上传队列（配置晚到、
     * 进程刚起来时上传队列还没建）。那种情况下若还等上传队列，下载队列的 {@code mPublisher}
     * 就一直为 null，自动下载的进度项永远不会出现在进度页。所以这里按
     * {@link UploadQueue} 同一条路径先起一条发布器顶上，等上传队列建起来再换回去。
     */
    private volatile UploadProgressPublisher mDownloadPublisher;
    /** 下载队列当前是否挂在上面那条兜底发布器上：上传队列出现时必须补挂一次 */
    private boolean mDownloadOnFallbackPublisher;
    /** 回收站：删除 hook 往里排，"上传空转"时搬。与下载同一个节拍 */
    private volatile TrashQueue mTrash;
    /** 删除方向的 hook。它只需要一个 Context 与回收站队列，与上传队列无关 */
    private volatile DeleteHook mDeleteHook;
    /** WebDAV original restore path, entered only by the Gallery's verified native request chain. */
    private volatile OriginalRestoreHook mOriginalRestoreHook;
    /** One-shot, registry-verified restore for a fixed Gallery-private request file. */
    private final MetadataRestoreJob mMetadataRestoreJob;
    /** Automatic old-remote mgs-meta/2 backfill (spec 8): independent thread/connection. */
    private final MetaBackfillHook mMetaBackfillHook;
    /** Protects registered WebDAV originals when Gallery's native slim operation runs. */
    private volatile SlimHook mSlimHook;
    private volatile NativeDownloadHook mNativeDownloadHook;
    private volatile Config mConfig;
    /** 宿主 Application 是否已经 onCreate：配置与它谁先到都有可能，两边都要能补建队列 */
    private volatile boolean mAppStarted;
    /** 模块 App 发来的命令广播的接收器；注册后要留着引用，注销时才找得到 */
    private volatile BroadcastReceiver mCommandReceiver;

    /**
     * 同一页任务被重复交回来的合并窗口。空间优化每完成一张都会把同一页再交一遍，
     * 每遍都要反射读完上千项再逐项查账本，真正干活的是同一批。窗口内首尾项与条数
     * 都一致时沿用上一次结论：拦截/放行不变，没入队的项下一轮照样会再交回来。
     */
    private static final long BATCH_COALESCE_MS = 1500L;
    private long mLastBatchAt;
    private int mLastBatchSize = -1;
    private String mLastBatchFirstKey;
    private String mLastBatchLastKey;
    /** 上一次确实把这一批交给队列了；没交成功时不许合并，否则会把上传饿死 */
    private boolean mLastBatchEnqueued;

    /**
     * 自驱扫描的最小间隔。相册的 {@code invokeList} 事件在系统同步关掉后彻底消失，模块只能
     * 自己查 cloud 表；但队列见底、前台切换、周期重扫都会触发它，不节流的话一次空闲能连扫
     * 十几遍。30 秒足够让"刚扫进来的那批"先传起来。
     */
    private static final long SELF_DRIVE_MIN_INTERVAL_MS = 30_000L;
    /** 上一次自驱扫描的时刻（epoch ms）；0 表示这一代还没扫过。 */
    private final java.util.concurrent.atomic.AtomicLong mSelfDriveLastAt =
            new java.util.concurrent.atomic.AtomicLong();

    private GalleryHooks(XposedInterface xposed, ClassLoader classLoader) {
        this.mXposed = xposed;
        this.mClassLoader = classLoader;
        this.mReader = CloudItemReader.create(classLoader);
        this.mMetadataRestoreJob = new MetadataRestoreJob(classLoader);
        this.mMetaBackfillHook = new MetaBackfillHook(classLoader);
    }

    public static GalleryHooks install(XposedInterface xposed, ClassLoader classLoader) {
        logCapabilityReport(classLoader);
        GalleryHooks hooks = new GalleryHooks(xposed, classLoader);
        hooks.installInvokeListHook();
        hooks.installUploadOutletHook();
        hooks.installAppStartHook();
        hooks.installDirtyCountHook();
        hooks.installSyncDoneTextHook();
        hooks.installBackupListHook();
        hooks.installOriginalRestoreHook();
        hooks.installSlimHook();
        hooks.installNativeDownloadHook();
        return hooks;
    }

    /**
     * 启动自检：一行 {@code capability_report} 说清这次装到的是哪个相册版本（G2026/G2024/none）、
     * 缺了哪些必需成员。只看声明，不实例化能力，所以不影响任何业务分支。
     *
     * <p>用宿主 ClassLoader 探测（{@link Profiles#registry}）；探测失败也只记一行 warn，
     * 版本识别不出来不该挡住装 Hook。
     */
    private static void logCapabilityReport(ClassLoader classLoader) {
        try {
            Profiles.registry(classLoader).logReport();
        } catch (Throwable t) {
            Logger.w("event=capability_report_failed", t);
        }
    }

    /**
     * 类查找：当前版本档案优先、写死的（新版）类名回落。
     * 两处都没有就抛 {@link ClassNotFoundException}，让各个 install 方法照旧打 {@code class_not_found}。
     */
    private static Class<?> requireClass(ClassLoader classLoader, String hardcodedName)
            throws ClassNotFoundException {
        Class<?> clazz = Profiles.resolveClass(classLoader, hardcodedName);
        if (clazz == null) {
            throw new ClassNotFoundException(hardcodedName);
        }
        return clazz;
    }

    /**
     * 热重载换代后的自举。
     *
     * <p>新 generation 的静态量与方法区都是新的，{@code mAppStarted} 必然是 false —— 可宿主
     * Application 明明早就 onCreate 过了（我们正跑在它的进程里），而框架**不会**为新一代重放
     * {@code GalleryApp.onCreate}，新的 {@code invokeList} hook 也要等相册下一轮脏项枚举
     * （真机实测 1~3 小时）才会被调到。
     * 少这一步的后果很直接：装完新版本，日志里 {@code install_done} 明明打了，
     * 备份却一动不动，看起来像"改坏了"，其实只是队列没起来。
     */
    public void resumeAfterHotReload() {
        Logger.i("event=queue_resume reason=hot_reloaded");
        mAppStarted = true;
        ensureQueue();
        NativeDownloadHook nativeDownload = mNativeDownloadHook;
        if (nativeDownload != null) nativeDownload.resume();
    }

    public void setConfig(Config config) {
        mConfig = config;
        mMetadataRestoreJob.setConfig(config);
        mMetaBackfillHook.setConfig(config);
        OriginalRestoreHook originalRestore = mOriginalRestoreHook;
        if (originalRestore != null) {
            originalRestore.setConfig(config);
        }
        SlimHook slimHook = mSlimHook;
        if (slimHook != null) {
            slimHook.setConfig(config);
        }
        UploadQueue queue = mQueue;
        if (queue != null) {
            queue.setConfig(config);
        } else if (mAppStarted) {
            // 进程已经起来了，队列却因为"配置还没下发"没建成：配置一到就补建，别再等一轮同步
            ensureQueue();
        }
        // 下载队列在第一次上传见底时才建，所以这里通常还是 null；建了的话就要把新配置推下去
        DownloadQueue download = mDownload;
        if (download != null) {
            download.setConfig(config);
        }
        // 删除 hook 与回收站同理：一个可能还没装（拿不到 Context），一个可能还没建
        DeleteHook deleteHook = mDeleteHook;
        if (deleteHook != null) {
            deleteHook.setConfig(config);
        }
        TrashQueue trash = mTrash;
        if (trash != null) {
            trash.setConfig(config);
        }
        if (mAppStarted) {
            // 用户在设置页拨开关 → 立刻按新配置扫一轮（关掉时 selfDriveScan 自己会拒绝）
            selfDriveScan("config_changed");
        }
    }

    private void installInvokeListHook() {
        try {
            Class<?> manager = requireClass(mClassLoader, CLS_UP_DOWNLOAD_MANAGER);
            Method invokeList = manager.getDeclaredMethod("invokeList", List.class, boolean.class);
            invokeList.setAccessible(true);
            mXposed.hook(invokeList)
                    .setId("gallery_invoke_list")
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        boolean blocked = false;
                        try {
                            blocked = handleInvokeList(chain.getArg(0));
                        } catch (Throwable t) {
                            // 替换模式下这里也要拦住。放行 chain.proceed() 就是把这批照片送给小米云 ——
                            // 用户明确要求"只传 WebDAV，不回退"，那宁可这一批这轮不动
                            // （localFlag 没被改，下一轮枚举还会交回来），也不能偷偷传上去
                            Config config = mConfig;
                            blocked = config != null && config.isReplace();
                            Logger.e("event=invoke_list_hook_failed blocked=" + blocked, t);
                        }
                        // 接管时不再入队到相册自己的执行器，返回值在调用点被忽略，返回 0 是安全的
                        if (blocked) {
                            return 0;
                        }
                        return chain.proceed();
                    });
            Logger.i("event=hook_registered method=UpDownloadManager.invokeList");
        } catch (NoSuchMethodException e) {
            Logger.e("event=method_not_found method=UpDownloadManager.invokeList", e);
        } catch (ClassNotFoundException e) {
            Logger.e("event=class_not_found class=" + CLS_UP_DOWNLOAD_MANAGER, e);
        } catch (Throwable t) {
            Logger.e("event=hook_failed method=UpDownloadManager.invokeList", t);
        }
    }

    private void installUploadOutletHook() {
        try {
            Class<?> manager = requireClass(mClassLoader, CLS_SFS_TRANSFER_MANAGER);
            Class<?> itemCls = requireClass(mClassLoader, CLS_REQUEST_CLOUD_ITEM);
            Class<?> descCls = requireClass(mClassLoader, CLS_UPLOAD_DESCRIPTOR);
            Class<?> ctrlCls = requireClass(mClassLoader, CLS_UPLOAD_CONTROLLER);
            Class<?> listenerCls = requireClass(mClassLoader, CLS_PROGRESS_LISTENER);
            Method doUpload = manager.getDeclaredMethod(
                    "doUpload", itemCls, descCls, ctrlCls, listenerCls);
            doUpload.setAccessible(true);
            Field filePath = descCls.getField("filePath");
            Field fileSize = descCls.getField("fileSize");
            mXposed.hook(doUpload)
                    .setId("gallery_upload_outlet")
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        OriginalStore.PathLease uploadLease = null;
                        try {
                            try {
                                Object desc = chain.getArg(1);
                                String path = (String) filePath.get(desc);
                                long size = fileSize.getLong(desc);
                                CloudItemReader.Item item = mReader == null
                                        ? null : mReader.read(chain.getArg(0));
                                Context context = HostContext.get(mClassLoader);
                                if (context == null || path == null || path.isEmpty()) {
                                    Logger.w("event=upload_outlet_hook_failed blocked=true reason="
                                            + (context == null ? "no_host_context" : "path_unavailable"));
                                    return null;
                                }
                                OriginalStore store = OriginalStore.get(context.getApplicationContext());
                                // Hold this read lease until native upload completes. SlimHook takes
                                // the matching write lease before switching localFile or deleting a
                                // source, so an upload cannot race the source replacement.
                                uploadLease = store.lockForUpload(new java.io.File(path));
                                boolean protectedPath = store.isProtectedUpload(new java.io.File(path),
                                        item == null ? null : item.rowId,
                                        item == null ? null : item.sha1);
                                if (protectedPath) {
                                    Logger.w("event=native_upload_blocked reason=managed_or_modified_original path=" + path);
                                    return null;
                                }
                                Config config = mConfig;
                                boolean shouldBeBlocked = config != null && config.isReplace();
                                if (shouldBeBlocked) {
                                    Logger.w("event=upload_outlet_unexpected file=" + path
                                            + " size=" + size
                                            + " reason=replace_mode_must_not_reach_xiaomi_cloud");
                                    // H1 normally consumes these requests. If an uncovered Gallery path
                                    // reaches the transport hook, do not leak it to Xiaomi cloud.
                                    return null;
                                } else {
                                    Logger.d("event=upload_outlet file=" + path + " size=" + size);
                                }
                            } catch (Throwable t) {
                                Logger.e("event=upload_outlet_hook_failed blocked=true", t);
                                // A read/registry failure at the last native upload boundary is not
                                // permission to upload an unclassified file. H1/UploadQueue can retry
                                // when the next batch arrives.
                                return null;
                            }
                            return chain.proceed();
                        } finally {
                            if (uploadLease != null) {
                                uploadLease.close();
                            }
                        }
                    });
            Logger.i("event=hook_registered method=GallerySFSFileTransferManager.doUpload");
        } catch (NoSuchMethodException e) {
            Logger.e("event=method_not_found method=GallerySFSFileTransferManager.doUpload", e);
        } catch (ClassNotFoundException e) {
            Logger.e("event=class_not_found class=" + CLS_SFS_TRANSFER_MANAGER, e);
        } catch (Throwable t) {
            Logger.e("event=hook_failed method=GallerySFSFileTransferManager.doUpload", t);
        }
    }

    /**
     * 进程启动即把队列拉起来。
     *
     * <p>队列原来只在第一次 {@code invoke_list} 时才创建，于是"相册什么时候枚举脏项"就决定了
     * 模块什么时候才开始干活。而相册只在它自己的排期上枚举（真机实测间隔 1~3 小时），
     * 重启相册后可能几小时都不动一下 —— 实测重启后连续观察几分钟，模块一条日志都没有。
     * 可 state.json 里存着几千条待传项，进程一起来就该接着传，没道理等相册发话。
     *
     * <p>在 {@code super.onCreate()} 之后建：那时 {@code GalleryApp.sGetAndroidContext()}
     * 一定已经可用，队列的持久化目录才拿得到。
     */
    private void installAppStartHook() {
        try {
            Class<?> appCls = requireClass(mClassLoader, CLS_GALLERY_APP);
            Method onCreate = appCls.getDeclaredMethod("onCreate");
            onCreate.setAccessible(true);
            mXposed.hook(onCreate)
                    .setId("gallery_app_start")
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            mAppStarted = true;
                            ensureQueue();
                            // 系统云同步关着时相册不会再来 invokeList：进程一起来就自己扫一轮脏行
                            selfDriveScan("app_start");
                            NativeDownloadHook nativeDownload = mNativeDownloadHook;
                            if (nativeDownload != null) nativeDownload.resume();
                            OriginalRestoreHook restoreHook = mOriginalRestoreHook;
                            if (restoreHook != null) {
                                restoreHook.onAppStart();
                            }
                            // 命令接收器与删除 hook 都要宿主 Context，而 install() 那一刻
                            // 启动还没走到这里（实测日志就是 command_receiver_unavailable
                            // reason=no_host_context）。放在 super.onCreate() 之后补装，
                            // 那时 GalleryApp.sGetAndroidContext() 一定可用
                            ensureCommandReceiver();
                            installDeleteHook();
                        } catch (Throwable t) {
                            // 建不起来只是"这一代没提前接上"，不能影响相册自己的启动
                            Logger.e("event=app_start_bootstrap_failed", t);
                        }
                        return result;
                    });
            Logger.i("event=hook_registered method=GalleryApp.onCreate");
        } catch (NoSuchMethodException e) {
            Logger.e("event=method_not_found method=GalleryApp.onCreate", e);
        } catch (ClassNotFoundException e) {
            Logger.e("event=class_not_found class=" + CLS_GALLERY_APP, e);
        } catch (Throwable t) {
            Logger.e("event=hook_failed method=GalleryApp.onCreate", t);
        }
    }

    private void installOriginalRestoreHook() {
        OriginalRestoreHook hook = new OriginalRestoreHook(mXposed, mClassLoader);
        hook.setConfig(mConfig);
        hook.install();
        mOriginalRestoreHook = hook;
    }

    /** 当前生效的配置；{@code mConfig} 会在配置变更时被整体替换，所以只取当时的快照 */
    private Config currentConfig() {
        return mConfig;
    }

    private void installSlimHook() {
        SlimHook hook = new SlimHook(mXposed, mClassLoader);
        hook.setConfig(mConfig);
        hook.setVideoRestorePolicy(() -> {
            OriginalRestoreHook restore = mOriginalRestoreHook;
            return restore != null && restore.canRestoreVideos();
        });
        hook.install();
        mSlimHook = hook;
        // 把相册自己的"空间优化"页面换成模块的页面（见 SlimEntryHook 的类注释）
        new SlimEntryHook(mXposed, mClassLoader, this::currentConfig).install();
    }

    private void installNativeDownloadHook() {
        // 配置随 hook 一起传进去：下载判据只认模块自己的开关（见 NativeDownloadHook.policyAllows），
        // 不再读宿主的 isAutoDownload / DownloadType / checkCondition
        NativeDownloadHook hook = new NativeDownloadHook(mXposed, mClassLoader,
                this::onNativeDownloadRequested, this::currentConfig);
        mNativeDownloadHook = hook;
        hook.setMetaBackfillKick(() -> mMetaBackfillHook.kick("native_download_tick"));
        hook.install();
    }

    /**
     * 宿主事件 / 模块周期重扫 / 回到前台都走这里：建队列、下发策略、请求一轮计划，
     * 顺手让上传侧也扫一眼脏行（系统云同步关掉后没有 {@code invokeList} 可等）。
     */
    private void onNativeDownloadRequested() {
        ensureDownloadQueue();
        selfDriveScan("native_tick");
        DownloadQueue queue = mDownload;
        NativeDownloadHook hook = mNativeDownloadHook;
        if (queue != null && hook != null) {
            queue.setHighQualityPolicy(hook::isHighQuality);
            queue.setDownloadPolicy(hook);
            queue.requestFromNative();
        }
    }

    /**
     * 接管相册界面上那句"正在同步 N 个照片和视频"里的 N。
     *
     * <p>那个 N 来自 {@code SyncStateInfo.getDirtyCount()}，也就是数据库里
     * {@code localFlag IN (7,8)} 的行数。替换模式下相册一批只交给我们 3 项（枚举是一批一批来的），
     * 这 3 项传完之前 localFlag 一直是 7/8，于是数字永远停在 3 —— 后面还积压着几千项，
     * 界面上完全看不出来。改成本模块队列的（在传 + 排队）之后才是真的"还剩多少要传"。
     *
     * <p>只改显示：同步调度用的是 {@code SyncStateUtil.getDirtyCount}（走
     * {@code MiSyncProcessInfoImpl} 的 SQL），不经过这个 getter，所以不会因为报了个大数字
     * 就被反复唤起同步任务。相册自己的 {@code updateDirtyCount} 照常按真实行数更新内部状态，
     * 我们只是把读出来的值换掉。
     */
    private void installDirtyCountHook() {
        try {
            Class<?> infoCls = requireClass(mClassLoader, CLS_SYNC_STATE_INFO);
            Method getDirtyCount = infoCls.getDeclaredMethod("getDirtyCount");
            getDirtyCount.setAccessible(true);
            mXposed.hook(getDirtyCount)
                    .setId("gallery_dirty_count")
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        try {
                            int[] override = overrideDirtyCount();
                            if (override != null) {
                                return override;
                            }
                        } catch (Throwable t) {
                            Logger.w("event=dirty_count_hook_failed detail=" + t);
                        }
                        return chain.proceed();
                    });
            Logger.i("event=hook_registered method=SyncStateInfo.getDirtyCount");
        } catch (NoSuchMethodException e) {
            Logger.e("event=method_not_found method=SyncStateInfo.getDirtyCount", e);
        } catch (ClassNotFoundException e) {
            Logger.e("event=class_not_found class=" + CLS_SYNC_STATE_INFO, e);
        } catch (Throwable t) {
            Logger.e("event=hook_failed method=SyncStateInfo.getDirtyCount", t);
        }
    }

    /**
     * 该报给相册的"还剩多少要传"，不该接管时返回 null 表示沿用宿主自己的数字。
     *
     * <p>替换模式下**一律**用队列口径，哪怕队列不健康：既然不再放行原链路，宿主那套
     * "localFlag IN (7,8)" 的数字就永远是它自己那 3 项的账，越大越离谱。
     * 非替换模式（原链路照常在跑）与队列还没建时仍返回 null。
     */
    private int[] overrideDirtyCount() {
        Config config = mConfig;
        if (config == null || !config.isReplace()) {
            return null;
        }
        UploadQueue queue = mQueue;
        if (queue == null) {
            return null;
        }
        return queue.queuedCounts();
    }

    /**
     * 全部传完之后界面上那句文字。
     *
     * <p>{@link #installDirtyCountHook()} 只是把 N 换成本模块队列的真实积压数，传完就是 0；
     * 而 {@code SyncTextLine.onSyncStatusChange} 的 SYNCING 分支对 0 不做特殊处理，
     * 于是页面停在"正在同步0个照片和视频"。这里把那一句换成相册自己的完成态文案
     * （见 {@link SyncTextHook}），只改文字，不动 SyncStatus，也不影响调度。
     */
    private void installSyncDoneTextHook() {
        new SyncTextHook(mXposed, this::queueIdle).install();
    }

    /**
     * 界面完成态判定：替换模式 + 队列已建 + 队列里一张都没剩。
     *
     * <p>在传的项本来就留在 {@link UploadQueue#queuedCounts()} 里，所以 0 就意味着
     * "既没排队也没在传"。非替换模式一律 false —— 原链路自己在跑，界面也该跟着它。
     */
    private boolean queueIdle() {
        Config config = mConfig;
        if (config == null || !config.isReplace()) {
            return false;
        }
        UploadQueue queue = mQueue;
        if (queue == null) {
            return false;
        }
        int[] counts = queue.queuedCounts();
        return counts[0] == 0 && counts[1] == 0;
    }

    /**
     * 接管相册"云同步列表"页（{@code BackupDetailActivity} + {@code BackupDetailFragment}）的列表口径。
     *
     * <p>那一页列的是"相册自己认为还没传上去"的行（{@code localFlag != 0} 且
     * {@code alias_sync_state = 3}），在替换模式下与本模块完全脱钩：真机实测同一时刻页面有
     * 1.3 万项、模块队列 pending 却是空数组。{@link BackupListHook} 把页面的选择条件收窄成
     * 队列里待上传的那些 cloud 行号，口径与上面 {@link #overrideDirtyCount()} 那句数字一致。
     */
    private void installBackupListHook() {
        try {
            new BackupListHook(mXposed, mClassLoader, this::pendingRowIds).install();
        } catch (Throwable t) {
            Logger.e("event=backup_list_hook_failed", t);
        }
    }

    /**
     * 该页要收窄到哪些 cloud 行号。
     *
     * @return null 表示这次别接管（非替换模式 / 队列没建 / 读不出来）；空数组表示队列是空的
     */
    private String[] pendingRowIds() {
        Config config = mConfig;
        if (config == null || !config.isReplace()) {
            return null;
        }
        UploadQueue queue = mQueue;
        if (queue == null) {
            return null;
        }
        return BackupListHook.pendingRowIds(queue);
    }

    /**
     * 装删除 hook，并把回收站队列建起来。
     *
     * <p>与上传/下载队列一样要等宿主 Context：回收站要读 cloud 表、要落盘 state.json，
     * 两件事都得有相册进程的 Context。所以这个钩子只负责"先把观察者挂上"，
     * 队列本身在 {@link #ensureQueue} 里一起建（那里已经拿到了 Context）。
     */
    private void installDeleteHook() {
        try {
            if (mDeleteHook != null) {
                return;
            }
            Context context = HostContext.get(mClassLoader);
            if (context == null) {
                // 与命令接收器同因：install() 那一刻启动还没走到 GalleryApp.onCreate。
                // 启动钩子会再调一次，所以这里不当作错误
                Logger.d("event=delete_hook_deferred reason=no_host_context");
                return;
            }
            DeleteHook hook = new DeleteHook(mXposed, mClassLoader, context.getApplicationContext());
            hook.setConfig(mConfig);
            hook.install();
            mDeleteHook = hook;
        } catch (Throwable t) {
            Logger.e("event=delete_hook_failed", t);
        }
    }

    /** 调用方必须持有 mLock */
    private void ensureTrashLocked() {
        if (mTrash != null) {
            return;
        }
        Config config = mConfig;
        if (config == null) {
            return;
        }
        Context context = HostContext.get(mClassLoader);
        if (context == null) {
            return;
        }
        mTrash = TrashQueue.get(context, config);
        DeleteHook hook = mDeleteHook;
        if (hook != null) {
            hook.setTrash(mTrash);
        }
        Logger.i("event=trash_queue_ready");
    }

    /**
     * 处理一次入队调用。
     *
     * @return true 表示模块已接管这批任务，调用方应直接返回 0 不再入队到相册执行器
     */
    @SuppressWarnings("unchecked")
    private boolean handleInvokeList(Object listObj) {
        if (!(listObj instanceof List)) {
            return false;
        }
        List<Object> raw = (List<Object>) listObj;
        Config config = mConfig;
        if (config == null || config.isOff()) {
            Logger.d("event=invoke_list skipped=" + raw.size() + " reason=module_off");
            return false;
        }
        // 替换模式的语义是"只传 WebDAV，不碰小米云"。所以这里的判据是**模式**，不是
        // "WebDAV 现在能不能用"：地址没填、服务器挂了、队列健康度掉到阈值 —— 这些都不该
        // 让照片改道小米云。拦下来最多是晚一点传（相册的 localFlag 没被改成 0，下一轮枚举
        // 还会把它们交回来），放行则是真的把数据传去了用户不想要的地方。
        boolean replaceMode = config.isReplace();
        if (mReader == null) {
            if (replaceMode) {
                Logger.w("event=invoke_list blocked_no_upload reason=reader_unavailable");
                return true;
            }
            // 非替换模式下读不到同步项时不能拦截，否则会出现相册不上传、模块也拿不到文件的空窗
            Logger.w("event=invoke_list not_blocked reason=reader_unavailable");
            return false;
        }

        List<CloudItemReader.Item> backup = new ArrayList<>();
        int thumbnails = 0;
        int others = 0;
        int unreadable = 0;
        String firstKey = batchEdgeKey(raw, 0);
        String lastKey = batchEdgeKey(raw, raw.size() - 1);
        long nowMs = System.nanoTime() / 1_000_000L;
        if (mLastBatchEnqueued && raw.size() == mLastBatchSize
                && nowMs - mLastBatchAt < BATCH_COALESCE_MS
                && firstKey != null && firstKey.equals(mLastBatchFirstKey)
                && lastKey != null && lastKey.equals(mLastBatchLastKey)) {
            Logger.d("event=invoke_list_coalesced total=" + raw.size());
            return replaceMode;
        }
        mLastBatchAt = nowMs;
        mLastBatchSize = raw.size();
        mLastBatchFirstKey = firstKey;
        mLastBatchLastKey = lastKey;
        mLastBatchEnqueued = false;
        // 这里**故意不截断**：以前有个 max_items_per_sync 上限，真机量下来它从来没生效过 ——
        // 相册每次只交来一页（实测最大 998 行），而上限默认就是 1000，等于永远不裁。
        // 调小它也只是把"一轮喂多少项"切碎，队列该涨还是涨（实测 12649 项待传），
        // 却会多出"这轮没入队的项下轮再来一遍"的空转，所以整条链路连同设置页那一项一起删了。
        // 每批的规模由宿主的分页决定，不由模块决定。
        for (Object rawItem : raw) {
            CloudItemReader.Item item = mReader.read(rawItem);
            if (item == null) {
                unreadable++;
                continue;
            }
            if (CloudItemReader.isThumbnailPriority(item.priority)) {
                thumbnails++;
            } else if (CloudItemReader.isBackupPriority(item.priority)) {
                backup.add(item);
            } else {
                others++;
            }
        }

        Logger.i("event=invoke_list total=" + raw.size()
                + " backup=" + backup.size()
                + " thumb=" + thumbnails
                + " other=" + others
                + " unreadable=" + unreadable
                + " mode=" + config.getReplaceMode()
                + " ready=" + config.isReady());

        if (!backup.isEmpty()) {
            StringBuilder sample = new StringBuilder();
            int n = Math.min(3, backup.size());
            for (int i = 0; i < n; i++) {
                sample.append(backup.get(i).toString()).append(" ");
            }
            Logger.d("event=invoke_list_sample " + sample);
        }

        boolean replace = config.isReplace();

        if (backup.isEmpty()) {
            if (replace) {
                // 替换模式下没有可入队的备份项也要拦住：放行就等于让这批去小米云。
                // 而它们没被标记（localFlag 没被改成 0），下一轮枚举还会再交回来
                Logger.w("event=invoke_list blocked_no_upload reason="
                        + (unreadable > 0 ? "items_unreadable" : "batch_unknown")
                        + " others=" + others + " thumb=" + thumbnails
                        + " unreadable=" + unreadable);
                return true;
            }
            if (unreadable > 0) {
                // 非替换模式：本批次有项读不出来，放行原链路比两边都不传安全
                Logger.w("event=invoke_list not_blocked reason=items_unreadable count=" + unreadable);
                return false;
            }
            if (thumbnails > 0 && others == 0) {
                // 纯缩略图批次：派生数据，不上行任何云
                return false;
            }
            Logger.w("event=invoke_list not_blocked reason=batch_unknown others=" + others
                    + " thumb=" + thumbnails);
            return false;
        }

        UploadQueue queue = ensureQueue();
        if (queue == null) {
            if (replace) {
                // 队列都建不起来（拿不到宿主 Context）也不能改道小米云：整批留在相册那边，
                // 下一轮枚举再试。宁可一直不动，也不能传到用户不想要的云上
                Logger.w("event=invoke_list blocked_no_upload reason=queue_unavailable");
                return true;
            }
            Logger.w("event=invoke_list not_blocked reason=queue_unavailable");
            return false;
        }
        try {
            queue.enqueue(backup);
            mLastBatchEnqueued = true;
        } catch (Throwable t) {
            Logger.e("event=enqueue_failed", t);
            mLastBatchEnqueued = false;
            // 入队炸了同样别改道：这批留在相册侧，下轮再来
            return replace;
        }
        return replace;
    }

    /** 一页任务的首/尾指纹：优先挑那种同一批里每次都一样、又不必整页反射读的字段。 */
    private String batchEdgeKey(List<Object> raw, int index) {
        if (index < 0 || index >= raw.size()) {
            return null;
        }
        CloudItemReader.Item item = mReader.read(raw.get(index));
        if (item == null) {
            return "null";
        }
        return item.priority + "|" + item.path + "|" + item.size;
    }

    /**
     * 建队列。启动时与首次入队时都会走到这里。
     *
     * <p>拿到宿主 Context 是前提：{@code GalleryApp.sGetAndroidContext()} 在 onCreate 之后
     * 一定可用，所以启动钩子里建是安全的。配置还没下发时不建 —— worker 起来第一圈会读到
     * null 而白睡 120 秒，不如等 {@link #setConfig} 到了再补建。
     */
    private UploadQueue ensureQueue() {
        UploadQueue queue = mQueue;
        if (queue != null) {
            return queue;
        }
        if (mConfig == null) {
            Logger.d("event=queue_deferred reason=config_not_ready");
            return null;
        }
        synchronized (this) {
            if (mQueue == null) {
                Context context = HostContext.get(mClassLoader);
                if (context != null) {
                    // WebDavClient 需要宿主 Context 才能挑"能出网的网络"（见 addressFor 的说明）：
                    // 设备上装了纯组网的 VPN 时，相册 UID 的默认路由会被送进一张没有默认路由、
                    // 也没有 DNS 的表，只有显式绑定到 Wi-Fi/移动网络那条路才解析得了、连得通
                    WebDavClient.setHostContext(context);
                    // config 必须随构造传入：worker 在构造函数里就启动，晚一步 setConfig
                    // 它第一圈就会读到 null 而白睡 120 秒
                    mQueue = UploadQueue.get(context, mConfig);
                    mQueue.setMarker(markSynced(context));
                    mQueue.setProgress(HostSyncState.create(mClassLoader));
                    // Downloads share progress reporting but follow Gallery's own native events.
                    // Upload-idle callbacks only drain the remote trash queue.
                    mQueue.setIdleListener(this::onUploadIdle);
                    Logger.i("event=queue_ready");
                } else {
                    Logger.w("event=queue_unavailable reason=no_host_context");
                }
            }
            // 回收站要读 cloud 表、要落盘，与上传队列同一条件（拿到宿主 Context）
            ensureTrashLocked();
            // 上传队列建好之后补挂一次：下载队列若先建，刚才挂的是兜底发布器，
            // 现在换成上传队列这条（一张进度页只该有一条心跳线程在发帧），并停掉兜底的
            rewireDownloadPublisherLocked();
            return mQueue;
        }
    }

    /**
     * 把下载队列从兜底发布器换到上传队列的发布器上。调用方必须持有 this 锁。
     *
     * <p>下载队列先建、上传队列后建时才会走到；反过来（上传已存在）下载建的时候
     * 就直接挂的上传那条，这里什么都不做。
     */
    private void rewireDownloadPublisherLocked() {
        DownloadQueue download = mDownload;
        UploadQueue upload = mQueue;
        if (download == null || upload == null || !mDownloadOnFallbackPublisher) {
            return;
        }
        UploadProgressPublisher publisher = upload.publisher();
        if (publisher == null) {
            return;
        }
        download.addQueueView(publisher);
        mDownloadOnFallbackPublisher = false;
        UploadProgressPublisher fallback = mDownloadPublisher;
        mDownloadPublisher = null;
        if (fallback != null) {
            // 停掉兜底心跳：它的队列视图里还有一条下载视图，留着会让同一帧发两遍
            fallback.stop();
        }
        Logger.i("event=download_progress_publisher_rewired");
    }

    /**
     * 建下载队列。与上传队列同一时刻、同一条件：都在拿到宿主 Context 之后。
     *
     * <p>下载线程等待相册原生自动下载事件；是否可下载由相册开关和原生条件判断。
     */
    private void ensureDownloadQueue() {
        synchronized (this) {
            if (mDownload != null) {
                return;
            }
            Config config = mConfig;
            if (config == null) {
                return;
            }
            Context context = HostContext.get(mClassLoader);
            if (context == null) {
                return;
            }
            DownloadQueue queue = DownloadQueue.get(context, config);
            NativeDownloadHook nativeDownload = mNativeDownloadHook;
            if (nativeDownload != null) {
                queue.setHighQualityPolicy(nativeDownload::isHighQuality);
                queue.setDownloadPolicy(nativeDownload);
            }
            // 发布器与上传队列是否存在无关：进度页要能看到下载项，就必须有一条在发帧的发布器。
            // 上传队列已经在时直接复用它的（上传/下载共用一张进度页），不在时按 UploadQueue
            // 同一条路径先起一条兜底发布器 —— 等上传队列建起来再由 rewireDownloadPublisherLocked
            // 换回上传那条，全程不会出现 mPublisher == null 的窗口
            UploadQueue upload = mQueue;
            UploadProgressPublisher publisher = upload == null
                    ? ensureDownloadPublisherLocked(context) : upload.publisher();
            if (publisher != null) {
                queue.addQueueView(publisher);
                mDownloadOnFallbackPublisher = upload == null;
            } else {
                Logger.w("event=download_queue_no_publisher");
            }
            // 用实例而不是方法引用：隐藏目录里的预览要走 adoptPreview（改既有云行），
            // 不是 ingest（宿主扫描器会建新行）
            queue.setIngest(new ScannerIngest(mClassLoader));
            mDownload = queue;
            Logger.i("event=download_queue_ready");
        }
    }

    /**
     * 下载队列专用发布器：上传队列还没建时先顶一条。调用方必须持有 this 锁。
     *
     * <p>与 {@link UploadQueue} 构造函数里 {@code UploadProgressPublisher.start(mContext)}
     * 是同一条路径、同一个包名定向广播，客户端不用区分是谁发的。
     */
    private UploadProgressPublisher ensureDownloadPublisherLocked(Context context) {
        UploadProgressPublisher publisher = mDownloadPublisher;
        if (publisher == null) {
            publisher = UploadProgressPublisher.start(context);
            mDownloadPublisher = publisher;
            Logger.i("event=download_progress_publisher_ready reason=upload_queue_absent");
        }
        return publisher;
    }

    /** Upload-idle cleanup is independent of Gallery's native download schedule. */
    private void onUploadIdle() {
        TrashQueue trash;
        synchronized (this) {
            trash = mTrash;
        }
        if (trash == null) {
            synchronized (this) {
                ensureTrashLocked();
                trash = mTrash;
            }
        }
        if (trash != null) {
            // 搬回收站不与下载抢线程：它整轮只有几个 MOVE，几十毫秒的事。
            // 真放到独立线程反而多一处生命周期要管
            try {
                trash.drain();
            } catch (Throwable t) {
                Logger.w("event=trash_drain_failed detail=" + t);
            }
        }
        // 队列见底：如果还有脏行（系统同步关掉后相册不会再交下来），自己补一批进去
        selfDriveScan("upload_idle");
    }

    /**
     * 模块自驱扫描：直接查相册的 cloud 表，把 {@code localFlag IN (7,8)} 的行交给上传队列。
     *
     * <p>这条链路是 OS1/OS3 解绑的核心 —— 相册的 {@code UpDownloadManager.invokeList} 是挂在
     * 小米云同步排期上的，系统里关掉云同步之后它不会再来，模块如果只等那个事件，
     * WebDAV 备份就会"一动不动"。扫描本身不判安全（体积上限、保护名单、账本去重在
     * {@code UploadQueue.enqueue} 里），这里只管"要不要扫、扫完交给谁"。
     *
     * <p>线程：调用点有相册主线程（{@code GalleryApp.onCreate}）、上传队列的收尾线程
     * （{@code onUploadIdle}）与 hook 回调（宿主事件）。查询本身是只读的 provider 查询，
     * 队列的 {@code enqueue} 自己带锁，因此不加额外线程约束；节流用 CAS 保证同一时刻只有
     * 一个调用真的去扫。
     */
    private void selfDriveScan(String reason) {
        Config config = mConfig;
        UploadQueue queue = mQueue;
        if (config == null || queue == null) {
            Logger.d("event=self_drive_scan_skipped reason=" + reason
                    + " detail=" + (config == null ? "no_config" : "no_queue"));
            return;
        }
        if (!config.isReady() || !config.isBackupEnabled()) {
            // 备份总开关关掉时连表都不查：用户的意图就是"模块别动"
            Logger.d("event=self_drive_scan_skipped reason=" + reason + " detail=backup_disabled");
            return;
        }
        long now = System.currentTimeMillis();
        long last = mSelfDriveLastAt.get();
        if (last != 0L && now - last < SELF_DRIVE_MIN_INTERVAL_MS) {
            return;
        }
        if (!mSelfDriveLastAt.compareAndSet(last, now)) {
            return;
        }
        Context context = HostContext.get(mClassLoader);
        if (context == null) {
            Logger.w("event=self_drive_scan_skipped reason=no_host_context");
            return;
        }
        List<CloudItemReader.Item> items;
        try {
            items = BackupSelfDrive.scan(context, config);
        } catch (Throwable t) {
            Logger.w("event=self_drive_scan_failed reason=" + reason, t);
            return;
        }
        try {
            // 规格 §8.1：同步开启且非只读时，随自驱节拍自动补旧远端缺失/v1 侧车（独立线程/连接）
            mMetaBackfillHook.kick(reason);
        } catch (Throwable t) {
            Logger.d("event=meta_backfill_kick_failed reason=" + t.getClass().getSimpleName());
        }
        if (items.isEmpty()) {
            return;
        }
        Logger.i("event=self_drive_scan_enqueue reason=" + reason + " rows=" + items.size());
        try {
            queue.enqueue(items);
        } catch (Throwable t) {
            Logger.w("event=self_drive_enqueue_failed reason=" + reason, t);
        }
    }

    /**
     * 只有替换模式才需要替相册标记：镜像模式下原链路照常跑，宿主上传成功自己会写 localFlag=0。
     * 模式可能被用户随时改，所以判据放在调用时而不是装配时。
     *
     * <p>分开记录模式（{@code local_flag_mode=per_target}）下更是**一个字节都不写**：
     * 那个开关的意思就是"别动相册那条记录，模块自己按目标分开记录"。此时相册的 {@code localFlag}
     * 会一直停在 7/8，界面上"正在同步 N 个"由模块接管（数字来自队列，仍然是对的），
     * 相册每轮枚举都会把同一批项重新交下来 —— 队列按 路径+大小+mtime 在当前目标那条记录里
     * 命中就直接跳过，不产生流量。代价是相册自己那份"脏项计数"永远归不了零，
     * 设置页的说明里写清楚了。
     */
    private SyncMarker markSynced(Context context) {
        MarkSynced target = new MarkSynced(context);
        return rowId -> {
            Config config = mConfig;
            if (config == null || !config.isReplace()) {
                return;
            }
            if (config.isLocalFlagPerTarget()) {
                // 只在 verbose 下输出：每传成功一项都会走这里，默认级别刷屏
                Logger.d("event=mark_synced_skipped reason=per_target row=" + rowId);
                return;
            }
            target.markSynced(rowId);
        };
    }

    /**
     * 接收模块 App 发来的命令广播（见 {@link ProgressProtocol#ACTION_COMMAND}）。
     *
     * <p>目前只有一条命令：把当前账号的"已上传"标记全部重置回未上传。它必须在**相册进程**
     * 里执行 —— 要写的是相册自己的 cloud provider，而注入进这个进程的代码用的是相册的 UID，
     * 天然有写权限；模块 App 进程没有。
     *
     * <p>注册时用 {@code RECEIVER_EXPORTED}：发送方是另一个 App（模块 App）的 UID，
     * 接收时检查发送方的签名权限，防止其他应用伪造维护命令。
     */
    private void ensureCommandReceiver() {
        try {
            if (mCommandReceiver != null) {
                return;
            }
            Context context = HostContext.get(mClassLoader);
            if (context == null) {
                Logger.d("event=command_receiver_deferred reason=no_host_context");
                return;
            }
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    try {
                        handleCommand(intent);
                    } catch (Throwable t) {
                        // 广播接收器里漏出去的异常会打死宿主的接收线程
                        Logger.e("event=command_failed", t);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ProgressProtocol.ACTION_COMMAND);
            int flags = Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_EXPORTED : 0;
            context.registerReceiver(receiver, filter,
                    "com.tongluosao.gallerysync.permission.COMMAND", null, flags);
            mCommandReceiver = receiver;
            Logger.i("event=command_receiver_registered");
        } catch (Throwable t) {
            Logger.e("event=command_receiver_failed", t);
        }
    }

    /** 执行一条来自模块 App 的命令。未知命令只留痕，不猜。 */
    private void handleCommand(Intent intent) {
        if (intent == null) {
            return;
        }
        String command = intent.getStringExtra(ProgressProtocol.EXTRA_COMMAND);
        if (command == null || command.isEmpty()) {
            return;
        }
        Logger.i("event=command_received command=" + command);
        if (ProgressProtocol.CMD_RESET_UPLOADED.equals(command)) {
            resetUploaded();
        } else if (ProgressProtocol.CMD_RESTORE_METADATA_ORIGINALS.equals(command)) {
            Context context = HostContext.get(mClassLoader);
            Config config = mConfig;
            if (context == null || config == null || !config.isReady()) {
                Logger.w("event=metadata_restore_job_skipped status=no_ready_context");
                return;
            }
            mMetadataRestoreJob.start(context, config);
        } else if (ProgressProtocol.CMD_TAKEOVER.equals(command)) {
            Context context = HostContext.get(mClassLoader);
            Config config = mConfig;
            if (context == null || config == null || !config.isReady()) {
                Logger.w("event=takeover_skipped reason=no_ready_context");
                return;
            }
            // 请求文件由相册进程自己写：模块 App 只发一条广播，不碰这份 JSON
            boolean takeoverDryRun = intent != null
                    && intent.getBooleanExtra("dryRun", false);
            if (!MetadataRestoreJob.writeTakeoverRequest(context, config, takeoverDryRun)) {
                Logger.w("event=takeover_skipped reason=request_write_failed");
                return;
            }
            boolean started = mMetadataRestoreJob.start(context, config);
            Logger.i("event=takeover_started started=" + started);
        } else if (ProgressProtocol.CMD_SLIM_START.equals(command)) {
            startSlimWorker(intent.getIntExtra(ProgressProtocol.EXTRA_CONCURRENCY, DEFAULT_SLIM_CONCURRENCY));
        } else if (ProgressProtocol.CMD_SLIM_STOP.equals(command)) {
            SlimWorker.get().stop();
        } else if (ProgressProtocol.CMD_META_BACKFILL.equals(command)) {
            mMetaBackfillHook.kick("command");
        }
    }

    /**
     * 启动模块自己的空间优化队列。
     *
     * <p>候选由 {@link SlimCandidates} 查，工作线程池在 {@link SlimWorker}；这里只做
     * "配置就绪 + 有候选" 这两道闸，然后把活交出去。一条队列同时只能有一轮在跑
     * （{@code start} 在跑着的时候会返回 false）。
     */
    private void startSlimWorker(int concurrency) {
        Context context = HostContext.get(mClassLoader);
        Config config = mConfig;
        if (context == null || config == null || !config.isReady()) {
            Logger.w("event=slim_start_skipped reason=no_ready_context");
            return;
        }
        if (!config.isSlimEnabled()) {
            // 空间优化总开关关掉：命令照收，活不干（与 NativeDownloadHook 的下载判据同口径）
            Logger.i("event=slim_start_skipped reason=module_slim_disabled");
            return;
        }
        List<Long> candidates;
        try {
            // 第 3 波：候选的精确过滤在 Java 侧按注册表状态判，SQL 只做粗筛（见 SlimCandidates）。
            candidates = SlimCandidates.collect(context, config,
                    OriginalStore.get(context.getApplicationContext()));
        } catch (Throwable t) {
            Logger.w("event=slim_start_skipped reason=registry_unavailable", t);
            return;
        }
        if (candidates.isEmpty()) {
            Logger.i("event=slim_start_skipped reason=no_candidates");
            return;
        }
        boolean started = SlimWorker.get().start(config, candidates, concurrency, 0);
        Logger.i("event=slim_start_result started=" + started
                + " candidates=" + candidates.size()
                + " concurrency=" + concurrency);
    }

    /**
     * 重置"已上传"标记并清掉模块自己的待传账，让这批照片重新走一遍完整备份。
     *
     * <p>两件事缺一不可：
     * <ol>
     *   <li>把相册的 {@code localFlag} 退回 7 —— 否则相册不会再把它们交给 {@code invokeList}
     *       （它的枚举谓词是 {@code localFlag != 0}），模块根本看不见它们。</li>
     *   <li>清掉模块的 done 记录 —— 否则相册交下来之后，队列按"路径+大小+mtime"命中旧记录，
     *       直接判成"这一份传过了"跳过，一个字节都不发。这条正是 AGENTS.md 里
     *       "换了目录之后备份就不动了"那个坑的同一个原因。</li>
     * </ol>
     */
    private void resetUploaded() {
        Context context = HostContext.get(mClassLoader);
        if (context == null) {
            Logger.w("event=reset_uploaded_failed reason=no_host_context");
            return;
        }
        try {
            int rows = new MarkSynced(context).resetUploaded();
            // 清完模块的账要立刻落盘：进程在下次正常落盘前被杀的话，
            // 旧 done 表会从 state.json 原样读回来，这次重置就白做了
            UploadQueue queue = mQueue;
            if (queue != null) {
                queue.resetLedger();
            }
            Logger.i("event=reset_uploaded_done rows=" + rows);
        } catch (Throwable t) {
            Logger.e("event=reset_uploaded_failed", t);
        }
    }

    /** 热重载交接：停掉上传与下载线程，新 generation 会从 state.json 重建队列 */
    public void shutdown() {
        UploadQueue queue;
        DownloadQueue download;
        UploadProgressPublisher downloadPublisher;
        TrashQueue trash;
        BroadcastReceiver receiver;
        OriginalRestoreHook restoreHook;
        synchronized (this) {
            queue = mQueue;
            mQueue = null;
            download = mDownload;
            mDownload = null;
            downloadPublisher = mDownloadPublisher;
            mDownloadPublisher = null;
            mDownloadOnFallbackPublisher = false;
            trash = mTrash;
            mTrash = null;
            receiver = mCommandReceiver;
            mCommandReceiver = null;
            restoreHook = mOriginalRestoreHook;
            mOriginalRestoreHook = null;
            mSlimHook = null;
            NativeDownloadHook nativeDownload = mNativeDownloadHook;
            mNativeDownloadHook = null;
            if (nativeDownload != null) nativeDownload.shutdown();
        }
        if (restoreHook != null) restoreHook.shutdown();
        mMetadataRestoreJob.shutdown();
        // 换代前把自己起的兜底心跳停掉；上传队列那条会跟着 queue.shutdown() 一起停
        if (downloadPublisher != null) {
            downloadPublisher.stop();
        }
        if (receiver != null) {
            try {
                HostContext.get(mClassLoader).unregisterReceiver(receiver);
            } catch (Throwable t) {
                // 注销失败最多是旧 receiver 还挂着；它只会回一条幂等的重置命令
                Logger.w("event=command_receiver_unregister_failed", t);
            }
        }
        if (queue != null) {
            queue.shutdown();
        }
        if (download != null) {
            download.shutdown();
        }
        if (trash != null) {
            trash.shutdown();
        }
    }
}
