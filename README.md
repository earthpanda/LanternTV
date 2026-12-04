# 灯塔 TV

**灯塔 TV 仅供技术交流与学习使用，是非抖音官方 App。** 详见 [免责声明](DISCLAIMER.md)。

Android TV 抖音内容浏览与播放样机，使用 Kotlin、XML、ViewBinding 和 Leanback。项目仍在开发中。

推荐、直播、搜索、账号内容以及播放列表等功能的接口和可用性仍在逐项验证。账号会话、风控和媒体地址有效性取决于上游服务。

## 构建

需要 JDK 17、Android SDK 35 和 NDK `29.0.14206865`。工程通过 Gradle composite build 直接使用相邻目录 `../PlaybackSDK` 的源码，构建时自动选择 SDK 对应的 debug 或 release 变体；不会回退到旧 AAR。若 SDK 位于其他位置，可使用 `-PplaybackSdkDir=<SDK源码目录>` 指定。

```powershell
.\gradlew.bat :app:assembleDebug --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

调试包输出在 `app/build/outputs/apk/debug/app-debug.apk`。`local.properties`、密钥、构建产物、设备验证截图及下载的参考 APK 不纳入仓库。

数据接口的交接和验证范围见 [数据接口分工与契约](docs/抖音数据接口分工与契约.md)，依赖来源见 [第三方声明](THIRD_PARTY_NOTICES.md)。`README-灯塔TV.md` 保留早期样机记录，部分功能描述已过时。
