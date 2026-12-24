package com.tongluosao.gallerysync.hook;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.tongluosao.gallerysync.core.AutoDownloadPolicy;
import com.tongluosao.gallerysync.core.Config;
import com.tongluosao.gallerysync.core.Logger;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import io.github.libxposed.api.XposedInterface;

/**
 * 模块自己的下载调度器：把"什么时候能下载"从相册的云同步开关上摘下来。
 *
 * <p><b>改造前是什么样</b>：这条链路读的是宿主的状态 ——
 * {@code GalleryPreferences$Sync.isAutoDownload()}、{@code getDownloadType()}、
 * {@code BatchDownloadManager.checkCondition()}、{@code canAutoDownload()}。于是用户在相册里
 * 关掉小米云同步（或者从未登录小米账号）之后，模块的 WebDAV 下载<b>跟着一起停</b>；
 * 而 {@code resume()} 走的是 {@code startBatchDownload}，宿主自己的排期关着时那次调用
 * 根本不产生任何下载。OS1（Android 13 相册 3.6/4.3 Java 后端）与 OS3（Android 16 HyperOS 3）
 * 都吃这一条，所以两边表现一致地"依赖系统开关"。
 *
 * <p><b>改造后</b>：
 * <ul>
 *   <li>判据只剩 {@link #policyAllows(Config, boolean, boolean)}：模块配置（就绪 + 备份总开关 +
 *       自动下载开关）+ 设备状态（前台或充电中，沿用宿主原来的省电口径）。宿主的云同步开关、
 *       DownloadType、checkCondition、canAutoDownload 一律不再参与；</li>
 *   <li>宿主事件（{@code startBatchDownload} / {@code onConditionChanged}）仍然被挂上，但只当
 *       "有人可能想下载了"的触发源，不再当判据；挂不上也不再 fail-closed —— 模块自己会用
 *       {@link #resume()} 起的周期重扫驱动下载；</li>
 *   <li>{@link #resume()} 不再调 {@code startBatchDownload}（那是把活交回宿主排期，宿主同步关着
 *       时就是空转），而是直接请求模块队列扫一轮，并每 {@link #SELF_DRIVE_INTERVAL_MS} 再来一次；</li>
 *   <li>{@link #isHighQuality()} 恒为 {@code false}：模块只补原图，不跟着宿主的
 *       DownloadType 在"缩略图 / 原图"之间摇摆。</li>
 * </ul>
 *
 * <p>日志口径：{@code hook_registered} / {@code native_download_hook_unavailable
 * reason=host_missing downloads_blocked=false} 说明的是<b>宿主事件源</b>在不在，
 * 不再代表"模块能不能下载"。
 */
final class NativeDownloadHook implements BooleanSupplier {

    private static final String MANAGER = "com.miui.gallery.cloud.download.BatchDownloadManager";

    /**
     * 模块自驱重扫周期。相册自己的排期在系统同步关掉后不会再来，模块必须自己看一眼注册表：
     * 10 分钟是"耗电"与"接管行不会等上一小时"之间的折中（真正的下载仍然受 Wi-Fi / 失败上限 /
     * 单轮上限约束，重扫本身只读注册表，不碰网络）。
     */
    static final long SELF_DRIVE_INTERVAL_MS = TimeUnit.MINUTES.toMillis(10);

    private final XposedInterface xposed;
    private final ClassLoader loader;
    private final Runnable request;
    private final Supplier<Config> configSupplier;
    /** 只用于观测的事件源，不再当判据；解析不到就留 null。 */
    private volatile Method startMethod;
    private volatile Method foregroundMethod;
    private volatile Method pluggedMethod;
    private final Object lifecycleLock = new Object();
    private volatile Object processLifecycle;
    private volatile Object lifecycleObserver;
    private volatile Method removeLifecycleObserverMethod;
    private volatile Handler mainHandler;
    private volatile boolean ready;
    private volatile boolean stopped;

    NativeDownloadHook(XposedInterface xposed, ClassLoader loader, Runnable request) {
        this(xposed, loader, request, null);
    }

    NativeDownloadHook(XposedInterface xposed, ClassLoader loader, Runnable request,
            Supplier<Config> configSupplier) {
        this.xposed = xposed;
        this.loader = loader;
        this.request = request;
        this.configSupplier = configSupplier;
    }

    /**
     * 挂宿主事件源。失败只意味着"少了一个唤醒点"，模块自己的周期重扫还在，
     * 所以不再像以前那样 fail-closed（以前这里一失败，WebDAV 下载就整条停掉）。
     */
    void install() {
        try {
            Class<?> manager = loader.loadClass(MANAGER);
            Method changed = manager.getDeclaredMethod("onConditionChanged", Context.class);
            startMethod = manager.getDeclaredMethod("startBatchDownload", Context.class, boolean.class);
            foregroundMethod = loader.loadClass("com.miui.gallery.util.MiscUtil")
                    .getDeclaredMethod("isAppProcessInForeground");
            pluggedMethod = loader.loadClass(
                    "com.miui.gallery.preference.GalleryPreferences$Sync")
                    .getDeclaredMethod("getIsPlugged");
            for (Method method : new Method[]{startMethod, changed, foregroundMethod, pluggedMethod}) {
                method.setAccessible(true);
            }
            // 宿主自己发起批量下载 / 条件变化时顺手让模块也扫一轮：它只是"多一个唤醒点"，
            // 不再决定模块能不能下载（判据见 policyAllows）。
            observe(startMethod, "gallery_native_auto_download_start");
            observe(changed, "gallery_native_download_conditions");
            ready = true;
            observeProcessForeground();
            Logger.i("event=hook_registered method=BatchDownloadManager.startBatchDownload"
                    + "/onConditionChanged policy=module_switches");
        } catch (Throwable failure) {
            ready = false;
            // 注意 downloads_blocked=false：宿主事件源缺了不影响模块自驱
            Logger.w("event=native_download_hook_unavailable reason=host_missing"
                    + " downloads_blocked=false", failure);
        }
    }

    private void observe(Method method, String id) {
        xposed.hook(method).setId(id)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!stopped) {
                        requestNow("host_event");
                    }
                    return result;
                });
    }

    /** 回到前台时重扫一轮：接管行的补下载不该等下一次相册排期。 */
    private void observeProcessForeground() {
        Runnable register = this::registerProcessForegroundObserver;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            register.run();
        } else {
            new Handler(Looper.getMainLooper()).post(register);
        }
    }

    private void registerProcessForegroundObserver() {
        synchronized (lifecycleLock) {
            if (stopped || lifecycleObserver != null) return;
            try {
                Class<?> ownerClass = loader.loadClass(
                        "androidx.lifecycle.ProcessLifecycleOwner");
                Object owner = ownerClass.getMethod("get").invoke(null);
                Object lifecycle = ownerClass.getMethod("getLifecycle").invoke(owner);
                Class<?> lifecycleClass = loader.loadClass("androidx.lifecycle.Lifecycle");
                Class<?> observerMarker = loader.loadClass(
                        "androidx.lifecycle.LifecycleObserver");
                Class<?> eventObserver = loader.loadClass(
                        "androidx.lifecycle.LifecycleEventObserver");
                Method addObserver = lifecycleClass.getMethod("addObserver", observerMarker);
                Method removeObserver = lifecycleClass.getMethod("removeObserver", observerMarker);
                InvocationHandler callback = (proxy, method, args) -> {
                    if ("onStateChanged".equals(method.getName()) && args != null
                            && args.length == 2 && "ON_START".equals(String.valueOf(args[1]))
                            && !stopped) {
                        requestNow("foreground");
                    }
                    if (method.getDeclaringClass() == Object.class) {
                        if ("equals".equals(method.getName())) return proxy == args[0];
                        if ("hashCode".equals(method.getName())) {
                            return System.identityHashCode(proxy);
                        }
                        if ("toString".equals(method.getName())) {
                            return "GallerySyncForegroundObserver";
                        }
                    }
                    return null;
                };
                Object observer = Proxy.newProxyInstance(eventObserver.getClassLoader(),
                        new Class<?>[]{eventObserver}, callback);
                processLifecycle = lifecycle;
                lifecycleObserver = observer;
                removeLifecycleObserverMethod = removeObserver;
                addObserver.invoke(lifecycle, observer);
                Logger.i("event=hook_registered source=ProcessLifecycleOwner.ON_START");
            } catch (Throwable failure) {
                processLifecycle = null;
                lifecycleObserver = null;
                removeLifecycleObserverMethod = null;
                Logger.w("event=native_download_foreground_observer_unavailable", failure);
            }
        }
    }

    @Override public boolean getAsBoolean() {
        if (stopped) return false;
        Config config = null;
        try {
            config = configSupplier == null ? null : configSupplier.get();
        } catch (Throwable failure) {
            Logger.w("event=native_download_config_unavailable", failure);
            return false;
        }
        return policyAllows(config, isForeground(), isPlugged());
    }

    /**
     * 下载判据（纯函数，JVM 单测直接钉）。
     *
     * <p>前两条是模块自己的开关；最后一条是宿主原来的省电口径（前台或充电中），
     * 与"云同步开不开"没有关系。
     *
     * @param config     当前配置；{@code null}（还没下发）时一律拒绝
     * @param foreground 相册进程是否在前台
     * @param plugged    设备是否在充电
     */
    static boolean policyAllows(Config config, boolean foreground, boolean plugged) {
        if (!AutoDownloadPolicy.moduleAllowsAutoDownload(config)) {
            return false;
        }
        return foreground || plugged;
    }

    private boolean isForeground() {
        Method method = foregroundMethod;
        if (method == null) {
            // 探测不到就当在前台：这只是省电启发式，不该因为它把下载拦死
            return true;
        }
        try {
            return Boolean.TRUE.equals(method.invoke(null));
        } catch (Throwable failure) {
            return true;
        }
    }

    private boolean isPlugged() {
        Method method = pluggedMethod;
        if (method == null) return false;
        try {
            return Boolean.TRUE.equals(method.invoke(null));
        } catch (Throwable failure) {
            return false;
        }
    }

    /**
     * 模块只补原图（{@code ORIGIN}），从不跟着宿主的 {@code DownloadType} 下缩略图。
     *
     * <p>以前这里返回 {@code DownloadType == THUMBNAIL}，那是把宿主的"下载类型"当成了
     * 模块的高质量策略：系统里选了缩略图，模块就只下缩略图 —— 下载回来的根本不是原图，
     * 空间优化之后再也恢复不出来。现在恒为 {@code false}：是否需要高质量原图由
     * {@code DownloadQueue} 自己的清单决定。
     */
    boolean isHighQuality() {
        return false;
    }

    private volatile Runnable mMetaBackfillKick;

    void setMetaBackfillKick(Runnable kick) {
        mMetaBackfillKick = kick;
    }

    /** 模块自驱：请求一次扫描，并把周期重扫挂上。 */
    void resume() {
        if (stopped) return;
        requestNow("resume");
        scheduleTick();
        Logger.i("event=native_download_self_drive interval_ms=" + SELF_DRIVE_INTERVAL_MS
                + " host_event_source=" + (ready ? "available" : "missing"));
    }

    private void requestNow(String reason) {
        try {
            request.run();
        } catch (Throwable failure) {
            Logger.w("event=native_download_request_failed reason=" + reason, failure);
        }
    }

    private void scheduleTick() {
        Handler handler = mainHandler();
        if (handler == null) return;
        handler.removeCallbacks(mTick);
        handler.postDelayed(mTick, SELF_DRIVE_INTERVAL_MS);
    }

    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            if (stopped) return;
            requestNow("periodic");
            try {
                // 规格 §8.1：NativeDownloadHook 周期 tick 也触发一次元数据回填（独立线程）
                Runnable metaKick = mMetaBackfillKick;
                if (metaKick != null) metaKick.run();
            } catch (Throwable ignored) {
                // 回填是附加动作，不能影响下载自驱
            }
            scheduleTick();
        }
    };

    private Handler mainHandler() {
        Handler handler = mainHandler;
        if (handler == null) {
            try {
                handler = new Handler(Looper.getMainLooper());
                mainHandler = handler;
            } catch (Throwable failure) {
                Logger.w("event=native_download_handler_unavailable", failure);
                return null;
            }
        }
        return handler;
    }

    void shutdown() {
        stopped = true;
        Handler handler = mainHandler;
        if (handler != null) {
            handler.removeCallbacks(mTick);
        }
        Object lifecycle;
        Object observer;
        Method removeObserver;
        synchronized (lifecycleLock) {
            lifecycle = processLifecycle;
            observer = lifecycleObserver;
            removeObserver = removeLifecycleObserverMethod;
            processLifecycle = null;
            lifecycleObserver = null;
            removeLifecycleObserverMethod = null;
        }
        if (lifecycle == null || observer == null || removeObserver == null) return;
        Runnable remove = () -> {
            try { removeObserver.invoke(lifecycle, observer); }
            catch (Throwable failure) {
                Logger.w("event=native_download_foreground_observer_remove_failed", failure);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) remove.run();
        else new Handler(Looper.getMainLooper()).post(remove);
    }
}
