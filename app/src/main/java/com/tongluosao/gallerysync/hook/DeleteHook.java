package com.tongluosao.gallerysync.hook;

import android.content.Context;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import com.tongluosao.gallerysync.core.Config;
import com.tongluosao.gallerysync.core.Logger;
import com.tongluosao.gallerysync.core.TrashQueue;

import io.github.libxposed.api.XposedInterface;

/**
 * 删除方向的 Hook：用户在相册里删掉一张照片时，把远端那一份排进回收站队列。
 *
 * <p><b>为什么挂这个点</b>：上传方向的 {@code UpDownloadManager.invokeList} 只管上传，
 * 删除走的是另一条完全平行的链路（{@code SyncOwnerDataFromLocal} 里
 * {@code localFlag == 2} 的分支 → {@code RetryOperation} → {@code DeleteCloudItem}），
 * 一个都碰不到。而 {@code DeleteMethod.delete} 是那两条路共同的入口：
 * 相册的 {@code CloudManager} 处理删除请求时调它，参数里带着 cloud 表的行号。
 *
 * <p><b>为什么用行号而不是路径</b>：这个方法的入参就是 {@code long[]} 行号，
 * 路径要回 cloud 表里查 `localFile` 才有。这不是绕远路 ——
 * 删除动作本身只知道"哪些行"，而回表反推能拿到与上传侧**同一套规则**算出来的远端路径。
 *
 * <p><b>只观测、不拦截</b>：返回原样放行，删除该怎么走还怎么走。
 * 模块在这里做的全部事情就是"记下来这一份的远端副本该进回收站了"。
 *
 * <p>WebDAV 删除同步只受模块开关控制，关闭时任何相册删除操作都不会入队。
 */
final class DeleteHook {

    private static final String CLS_DELETE_METHOD =
            "com.miui.gallery.provider.cloudmanager.method.cloud.delete.DeleteMethod";

    private final XposedInterface mXposed;
    private final ClassLoader mClassLoader;
    private final Context mContext;
    private volatile Config mConfig;
    private volatile TrashQueue mTrash;

    DeleteHook(XposedInterface xposed, ClassLoader classLoader, Context context) {
        mXposed = xposed;
        mClassLoader = classLoader;
        mContext = context;
    }

    void setConfig(Config config) {
        mConfig = config;
    }

    void setTrash(TrashQueue trash) {
        mTrash = trash;
    }

    void install() {
        try {
            Class<?> cls = mClassLoader.loadClass(CLS_DELETE_METHOD);
            // 8 参那个重载：只有它带 arrayList2（"真的删掉了哪些"）与 deleteReason，
            // 6 参那个只是转调它。挂外层才能同时看到两者
            Method delete = null;
            for (Method candidate : cls.getDeclaredMethods()) {
                if (!"delete".equals(candidate.getName())) {
                    continue;
                }
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length == 8 && params[4] == long[].class && params[5] == int.class) {
                    delete = candidate;
                    break;
                }
            }
            if (delete == null) {
                Logger.w("event=method_not_found method=DeleteMethod.delete/8");
                return;
            }
            delete.setAccessible(true);
            mXposed.hook(delete)
                    .setId("gallery_delete")
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        try {
                            // DEX: (context, db, manager, arrayList, ids, deleteOptions,
                            //       affectedRows, deleteReason).
                            Object idsArg = chain.getArg(4);
                            long[] ids = idsArg instanceof long[] ? (long[]) idsArg : null;
                            handleDelete(ids);
                        } catch (Throwable t) {
                            // 观测失败绝不能影响相册自己的删除流程
                            Logger.w("event=delete_hook_failed detail=" + t);
                        }
                        return chain.proceed();
                    });
            Logger.i("event=hook_registered method=DeleteMethod.delete");
        } catch (ClassNotFoundException e) {
            Logger.w("event=class_not_found class=" + CLS_DELETE_METHOD);
        } catch (Throwable t) {
            Logger.e("event=hook_failed method=DeleteMethod.delete", t);
        }
    }

    private void handleDelete(long[] ids) {
        Config config = mConfig;
        TrashQueue trash = mTrash;
        if (ids == null || ids.length == 0 || trash == null || !TrashQueue.allowsSync(config)) {
            return;
        }
        List<String> remotePaths = TrashQueue.remotePathsOf(mContext, config, ids);
        if (remotePaths.isEmpty()) {
            Logger.d("event=delete_no_remote count=" + ids.length);
            return;
        }
        Logger.i("event=delete_detected ids=" + ids.length + " remote=" + remotePaths.size());
        trash.schedule(new ArrayList<>(remotePaths));
    }
}
