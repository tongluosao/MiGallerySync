<img src="docs/branding/MiGallerySync.svg" alt="" width="88" align="right">

# MiGallerySync

把小米相册里的照片和视频备份到自己的 WebDAV 服务器。通过 LSPosed 接入小米相册，支持自动备份、下载原图和空间优化。

[下载稳定版](https://github.com/tongluosao/MiGallerySync/releases/latest) · [所有版本](https://github.com/tongluosao/MiGallerySync/releases) · [反馈问题](https://github.com/tongluosao/MiGallerySync/issues)

> [!IMPORTANT]
> 空间优化会用预览图替换本地原片。请先用少量照片验证上传和原图下载，并为重要照片保留一份独立备份。

## 快速开始

准备好 LSPosed（libxposed API 102）和可读写的 WebDAV 账号。HyperOS 4 还需授予模块 Root 权限，用于写入相册配置和读取运行状态。

1. 安装 APK，在 LSPosed 中启用模块，作用域勾选「相册」（`com.miui.gallery`），然后强行停止并重新打开相册。
2. 打开 MiGallerySync 的「云端存储」，填写 WebDAV 地址、账号、密码和远端根目录，点击「测试连接」。
3. 在「同步相册」中先选一个小相册，回到首页开启「自动备份到云端」。HyperOS 4 上点击「重启相册并应用」。
4. 连接 Wi-Fi，在「传输」中查看进度。完成后到 WebDAV 打开一张原图，确认备份可用。

首次安装时，首页功能、原图恢复和演练模式默认关闭。**升级**时直接覆盖安装同签名的 APK，强行停止并重新打开相册即可，无需重新配置或全量核对。

## 备份与恢复

| 使用场景 | 操作与注意事项 |
| --- | --- |
| 小米云同步 | WebDAV 备份可独立运行。如果只想备份到 WebDAV，或打算使用空间优化，建议关闭小米云自动备份。 |
| 释放本机空间 | 开启「允许空间优化」。优化后本地保留预览图，取回原片需要联网且 WebDAV 可用。 |
| 自动补齐 | 开启「自动补齐缺失照片」后，可按需从 WebDAV 下载本地缺失的原图。 |
| 找回原图 | 单张照片可在相册中点「下载原图」。批量恢复时使用「原图恢复」，期间暂停上传，完成后关闭「启用恢复」并重启相册。 |
| 同步删除 | 按需开启「删除同步到云端回收站」。开启后，从相册删除照片也会将对应的 WebDAV 文件移入回收站。 |

**流量**　默认仅在 Wi-Fi 下上传。模块会回读原文件，核对大小和 SHA-256。备份 1 GB 新文件通常还会产生约 1 GB 下载流量。

**数据与隐私**　迁移原图时请一并保留元数据目录 `.mgs-meta`，其中可能包含拍摄时间、位置等信息。WebDAV 密码以明文保存在 LSPosed 数据库中，建议使用独立账号。

## 常见问题

### 备份没有继续，怎么办？

先检查 Wi-Fi、服务器连接、所选相册和「启用恢复」开关。若首页提示备份已暂停，点击「应用当前备份设置」并重启相册。「已记录」可能包含待处理和失败的文件，实际结果请看「传输」。

如果误删了云端文件或刚修复服务器权限，可在「高级与调试 → 维护」选择「重新核对云端备份」，再重启相册。全量核对会回读云端文件，补传缺失或确认为空的原片，保留有冲突的非空文件。

### 如何提交日志？

复现问题后，在「高级与调试」底部的「问题反馈」点击「导出脱敏日志」。检查系统下载目录中的 `MiGallerySync-*.txt`，将它和复现步骤一起附到 Issue 中。请勿上传原始日志。

如需记录传输细节，先在「高级与调试 → 维护」开启「详细日志」，30 分钟后自动关闭。

## 兼容性

适用于搭载 HyperOS 的小米和 Redmi 手机及平板。下表仅列出已测试的组合，其他机型和系统版本也可尝试。具体功能取决于小米相册版本。

**真机测试记录**

| 机型 | 系统 | 小米相册 |
| --- | --- | --- |
| Redmi K50 Pro | HyperOS 4.0.5.0 · Android 17 | 5.4.2.26-1008-cn |
| Redmi K50 Pro | HyperOS 3 · Android 16 | 4.3.1.6（模块 1.2.32 实测） |
| 小米平板 5 | HyperOS 1 · Android 13 | 3.6.2.10 |

[默认设置](app/src/main/java/com/tongluosao/gallerysync/core/Config.java) · [HyperOS 4 设置映射](app/src/main/java/com/tongluosao/gallerysync/ui/SettingsMirror.kt)

## 项目声明

本项目与小米公司无关联，开发与测试使用了 AI 辅助工具。模块会修改本地和云端文件，使用者须自行承担数据丢失等风险，并遵守所在地法律及存储服务条款。

[MIT 许可证](LICENSE) · [第三方许可声明](THIRD_PARTY_NOTICES.md)
