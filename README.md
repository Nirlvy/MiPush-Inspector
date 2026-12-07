# MiPush Inspector

在 MIUI / 小米澎湃 OS 上检查当前 Android 用户的应用，查看 MiPush SDK 组件、标准本地注册凭据和小米服务框架（XMSF）状态。应用使用 Kotlin 和 Jetpack Compose，支持 Android 8.0 及以上，界面采用澎湃风格并跟随系统日间和深色主题。

## 使用

从 [Android APK 构建记录](https://github.com/Nirlvy/MiPush-Inspector/actions/workflows/android.yml) 打开成功的运行，下载并解压 `MiPush-Inspector-debug`，安装其中的 APK。打开 **MiPush 检测** 后会自动列出应用并读取凭据。首次读取时可在设备的 Root 管理器中授权。拒绝授权时仍可查看清单组件和框架信息。下拉列表或点右上角刷新可重新扫描。

按应用名或包名搜索，或通过概览计数和横向筛选栏切换分类。应用详情显示判断依据、SDK 组件和接收器声明。曾注册的记录会显示 `mipush.xml` 的最后修改时间，列表显示简写，详情显示完整时间和相对时间。该时间取自本机文件系统。

若大量应用显示“不可读取”，点 **查看读取失败原因** 可查看各类原因及数量。Root 授权与注册记录可判定数量分别显示。Android 的应用数据隔离可能使普通 Root 会话看不到其他包的目录。遇到应用目录缺失时，检测工具通过支持 `--mount-master` 的 Root 管理器在全局挂载视图内复查这些包。复查失败时保留原有证据，不调整系统设置或文件权限。

| 结果 | 依据 |
| --- | --- |
| 曾注册 | 标准偏好文件内有非空字符串 `regId`。详情分别显示 `valid=true`、`false` 或缺少字段。失效记录仍是历史证据。 |
| 未发现 | 可以访问应用数据目录，但标准文件缺失，或已读到的标准文件没有非空 `regId`。清除数据、重装和自定义存储均会影响本地证据。 |
| 不可读取 | 未获 Root、路径或属主异常、权限受限、XML 无法解析，或存在 Android 偏好备份。0 字节文件显示为 `EMPTY_FILE`（标准文件为空），超过 256 KiB 显示为 `TOO_LARGE`（超过读取上限）。 |
| 实时通道未知 | 本地快照无法验证服务器会话和消息送达。适用于上面所有分类。 |

**SDK 迹象**来自已安装清单中的已知 MiPush 服务、接收器和 Activity（包括停用组件）。**XMSF** 概览显示版本、系统包标志、应用启用状态和已知推送服务声明的数量。

### 清除注册状态

在应用详情中点 **清除注册状态**，确认后由 Root 助手删除所选应用标准数据目录中的 `mipush.xml` 和 `mipush.xml.bak`。确认框默认勾选 **同时强行停止该应用（推荐）**。操作结束后会重新读取目标应用的注册状态。小米服务框架和 MiPush 检测自身受保护。目标应用下次启动时可能重新注册。

### 诊断与本机通知栏测试

- 概览中的 **框架诊断** 显示小米服务框架的版本、启用状态、服务声明，以及当前用户的活跃 `XMPushService` 查询结果。
- 应用详情中的 **通道诊断** 先显示目标应用的本地注册记录、通知权限或策略、后台运行限制、待机分组和 `RECEIVE_MESSAGE` 接收器声明，再显示小米服务框架状态。活跃服务及受支持的 AppOps 和待机分组查询使用 Root。Android 13 及以上可直接读取目标应用的通知权限授予状态。
- 展开 **查看框架诊断结果** 后，点击 **本机通知栏测试**，由 MiPush 检测通过 **推送测试通知** 频道提交一条本机通知。Android 13 及以上仅在点击此按钮且尚未授权时请求 `POST_NOTIFICATIONS`。

应用离线运行，无联网权限。真实云端推送需要由目标应用的服务端使用 AppSecret 发起。

## 数据来源和读取边界

小米的[客户端接入指南](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1544)说明了成功注册回调和 RegID。本项目复核了友盟分发的 [7.12.4 AAR](https://repo.maven.apache.org/maven2/com/umeng/umsdk/xiaomi-push/7.12.4/) 中的 `MiPush_SDK_Client_7_12_4-C.jar`。`com.xiaomi.mipush.sdk.b` 和其内部类通过 `getSharedPreferences("mipush", 0)` 读取字符串 `regId` 与布尔值 `valid`。旧版 [AppInfoHolder](https://github.com/XEonAX/ANXGalllery/blob/af2e3c031d1857fa25636ada923652b66a37ff9e/src/ANXGallery/sources/com/xiaomi/mipush/sdk/AppInfoHolder.java) 也保留了注册记录写入与失效标记逻辑。已知 XMSF 服务名称来自 [PushServiceClient](https://github.com/XEonAX/ANXGalllery/blob/af2e3c031d1857fa25636ada923652b66a37ff9e/src/ANXGallery/sources/com/xiaomi/mipush/sdk/PushServiceClient.java)。

扫描以 PackageManager 返回的当前用户应用及默认数据目录为准，在标准 CE 或 DE 目录内读取 `shared_prefs/mipush.xml`。其他用户、双开空间、非默认目录、Hybrid 子记录和应用自定义凭据不在本次扫描范围内。文件可能随 SDK 或 ROM 版本变化。

Root 助手随本 APK 启动，按目录描述符逐级访问标准路径，校验属主和文件类型。扫描阶段以只读方式打开文件，限制 XML 大小，界面仅接收包名、证据分类和文件时间。清除操作先核验两个候选文件，再删除通过校验的文件。

## 构建与测试

安装 JDK 17 或 21、Android SDK Platform 36 和 Build Tools 36.0.0，在项目根目录运行：

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Windows 使用 `gradlew.bat`。APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。CI 使用临时调试签名，不同构建的 APK 可能无法互相覆盖安装。

单元测试覆盖 XML 读取、助手协议、文件时间、服务状态、AppOps、待机分组和诊断结果失效。CI 在一次性 AOSP 模拟器内用检测工具自身的合成样本验证扫描与清除协议、XML 实体、0 字节文件、文件时间、符号链接和偏好备份，并检查清除时保留同目录的其他文件。小米设备上的 Root 授权、厂商 SELinux 策略和通知行为需在对应设备上验证。
