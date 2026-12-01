# 灯塔 TV

Android TV 抖音内容浏览与播放样机，使用 Kotlin、XML、ViewBinding 和 Leanback。项目仍在开发中。

推荐、直播、搜索、账号内容以及播放列表等功能的接口和可用性仍在逐项验证；账号会话、风控和媒体地址有效性取决于上游服务。项目并非抖音官方客户端。

## 构建

需要 JDK 17、Android SDK 35；使用工程已提供的本地播放器组件构建。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

调试包输出在 `app/build/outputs/apk/debug/app-debug.apk`。`local.properties`、密钥、构建产物、设备验证截图及下载的参考 APK 不纳入仓库。

数据接口的交接和验证范围见 [数据接口分工与契约](docs/抖音数据接口分工与契约.md)，依赖来源见 [第三方声明](THIRD_PARTY_NOTICES.md)。`README-灯塔TV.md` 保留早期样机记录，部分功能描述已过时。
