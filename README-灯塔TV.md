# 灯塔 TV：Android TV 多内容源样机

**灯塔 TV 仅供技术交流与学习使用，是非抖音官方 App。** 详见 [免责声明](DISCLAIMER.md)。

灯塔 TV 是独立 APK，用于验证读取平台内容并自行制作电视列表。首页、登录页及播放器页使用 Kotlin、XML、ViewBinding 和 RecyclerView；不使用 Jetpack Compose。最低 Android 8.0 / API 26。

- 抖音：复用参考项目的数据与会话实现，获取游客推荐、封面、作者和播放信息；扫码登录使用平台网页，账号同步能力尚未完成验证。
- 快手：游客推荐接口当前未验证可用；红果：仅预留入口。
- 播放页通过 `TextureView` 输出。确认键播放/暂停，上下切换视频，菜单键打开播放列表；左右短按跳转，长按逐步加速预览、松开后跳转。返回按当前页面层级收起或退出。样机尚未实现 PlayTV 所有设置与播放功能。
- 播放请求由应用内生命周期绑定的本机转发层处理 HTTPS 跳转、请求头与 Range；播放器只访问带随机路径的本机地址。抖音 Cookie 仅发送到对应平台域名。转发层随切换或退出关闭，不缓存内容，应用无外部转发端口。

## 验证记录

2026-12-01，旧的 ExoPlayer 版本在 Android 14 设备 `10.192.35.192:5555` 上成功读取推荐并显示播放画面。

设备日志曾显示部分媒体请求返回 HTTP 403，播放器报告 `SOURCE_IO`。随后增加应用内媒体转发处理，自动测试覆盖 Range 透传、路径限制、跳转地址固定及 Cookie 域名约束。新版在同一台设备实播显示画面；定位实测从 69.261 秒跳到 79.261 秒，从 107.792 秒跳到 96.690 秒。下键切换至下一条并用菜单键打开播放列表。连续长按的实体遥控器行为和更多视频仍需验证。

## 来源与构建

项目基于 [EDwinpzy/douyin-tv](https://github.com/EDwinpzy/douyin-tv) 提交 `6e5a190` 的数据与会话实现，保留 [MIT 许可](LICENSE) 和 [第三方声明](THIRD_PARTY_NOTICES.md)。源码、平台内容许可及用户授权分别核对。

JDK 17、Android SDK 35：

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`，应用 ID `com.example.lanterntv`。
