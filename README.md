# MiPush Inspector

在原生 MIUI / 小米澎湃 OS 上检查当前 Android 用户的应用，显示 MiPush SDK 组件、标准本地注册凭据和小米服务框架（XMSF）的状态。支持 Android 8.0 及以上，使用 Kotlin 和 Jetpack Compose。

## 使用

从 [Android APK 构建记录](https://github.com/Nirlvy/MiPush-Inspector/actions/workflows/android.yml) 打开成功的运行，下载并解压 `MiPush-Inspector-debug`，安装其中的 APK。打开 **MiPush 检测**，点 **开始检查**，在设备的 Root 管理器中授权。拒绝授权时仍可查看公开的组件和框架信息。

结果可按应用名或包名搜索。横向筛选栏显示全量统计，点击分类筛选，点击应用查看原始组件名称及注册判断依据。

若大量应用显示“不可读取”，点 **查看读取失败原因** 可查看各类原因及数量。Root 授权与注册记录可判定数量分别显示。Android 的应用数据隔离可能使普通 Root 会话看不到其他包的目录。遇到应用目录缺失时，检测工具通过支持 `--mount-master` 的 Root 管理器在全局挂载视图内复查这些包。复查失败时保留原有证据，不调整系统设置或文件权限。

| 结果 | 依据 |
| --- | --- |
| 曾注册 | 标准偏好文件内有非空字符串 `regId`。详情分别显示 `valid=true`、`false` 或缺少字段。失效记录仍是历史证据。 |
| 未发现 | 可以访问应用数据目录，但标准文件缺失，或已读到的标准文件没有非空 `regId`。清除数据、重装和自定义存储均会影响本地证据。 |
| 不可读取 | 未获 Root、路径或属主异常、权限受限、XML 损坏、文件超过 256 KiB，或存在 Android 偏好备份。 |
| 实时通道未知 | 本地快照无法验证服务器会话和消息送达。适用于上面所有分类。 |

**SDK 迹象**来自已安装清单中的已知 MiPush 服务、接收器和 Activity（包括停用组件）。仅发现组件不会把应用归入“曾注册”。**XMSF** 显示当前用户可见的 `com.xiaomi.xmsf`、版本、系统包标志、应用启用状态及已知推送服务声明。未验证框架签名，不推测 ROM 私有数据库的含义。

## 数据来源和读取边界

小米的[客户端接入指南](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1544)说明了成功注册回调和 RegID。本项目复核了友盟分发的 [7.12.4 AAR](https://repo.maven.apache.org/maven2/com/umeng/umsdk/xiaomi-push/7.12.4/) 中的 `MiPush_SDK_Client_7_12_4-C.jar`。`com.xiaomi.mipush.sdk.b` 和其内部类通过 `getSharedPreferences("mipush", 0)` 读取字符串 `regId` 与布尔值 `valid`。旧版 [AppInfoHolder](https://github.com/XEonAX/ANXGalllery/blob/af2e3c031d1857fa25636ada923652b66a37ff9e/src/ANXGallery/sources/com/xiaomi/mipush/sdk/AppInfoHolder.java) 也保留了注册记录写入与失效标记逻辑。已知 XMSF 服务名称来自 [PushServiceClient](https://github.com/XEonAX/ANXGalllery/blob/af2e3c031d1857fa25636ada923652b66a37ff9e/src/ANXGallery/sources/com/xiaomi/mipush/sdk/PushServiceClient.java)。

扫描以 PackageManager 返回的当前用户应用及默认数据目录为准，在标准 CE 或 DE 目录内读取 `shared_prefs/mipush.xml`。其他用户、双开空间、非默认目录、Hybrid 子记录和应用自定义凭据不在本次扫描范围内。文件可能随 SDK 或 ROM 版本变化。

Root 助手随本 APK 启动，校验 UID、文件类型与大小，按只读描述符逐级打开目录，不跟随应用控制的符号链接。交给界面的只有包名和判断结果。应用没有联网权限，不保留扫描历史，不输出 RegID、AppToken、regSec 或 XML 内容，不调用注册接口，不修改系统框架。

## 构建与测试

安装 JDK 17 或 21、Android SDK Platform 36 和 Build Tools 36.0.0，在项目根目录运行：

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Windows 使用 `gradlew.bat`。APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。CI 使用临时调试签名，不同构建的 APK 可能无法互相覆盖安装。

单元测试覆盖标准字段、失效记录、嵌套或重复字段、缺失凭据及损坏 XML。CI 另外在一次性 AOSP 模拟器内向检测工具自身的私有目录写入合成样本，核对打包后的 Root 助手协议、符号链接、偏好备份和读取分类。原生小米系统上的授权窗口、厂商 SELinux 策略和实际安装应用仍需在对应设备验证。
