# 抖音 TV 接口与参考项目调研

调研时间：2026-12-01。目标是在灯塔 TV 上使用用户自己的抖音内容和账号，并提供遥控器友好的界面。本轮只阅读公开源码和项目说明，没有登录账号、调用账号写接口、安装参考 APK 或重新验证线上接口；下文“已有实现”只表示源码里有实现，不表示当前账号和设备一定可用。相关接口是参考项目使用的网页或移动网页接口，并非已确认的官方开放平台接口。

## 最重要的发现

1. 灯塔 TV 已经带有 EDwinpzy 项目的大部分抖音数据层：推荐、评论、弹幕、搜索、用户资料、作品、合集、收藏、稍后再看、历史、直播等都有方法。但当前页面只调用了 `loadShortVideos(1)`，展示视频封面、标题、作者和播放画面；没有接入上述其他能力。
2. 推荐数据中已经映射作者头像、作者 ID、视频时长、宽高、点赞数和评论数等字段，当前页面转换为 `CardItem` 时丢掉了这些信息。以后做页面时可先保留并展示，不需要先增加接口。
3. EDwinpzy 参考项目已经把很多接口接到 TV 页面，README 记录过部分 S621 真实账号验证；但那是参考项目的结果，不是灯塔 TV 当前设备的验证。搜索曾返回 `verify_check`；收藏和关注写操作仍有待复测或不稳定的记录。
4. 登录成功不等于所有账号能力可用。收藏、稍后、历史、关注及播放进度需要分别验证会话、响应和手机端同步；每一项都有可能受账号权限、风控和接口变动影响。
5. AxTV 的公开 README 描述了推荐、关注、精选、热榜、搜索、评论、直播和个人中心等更宽的能力，但当前下载的仓库明确说明**源码不公开**；其实现细节只能当作作者说明，不能当作已核对源码。

## 接口清单：灯塔 TV 已有的数据层

路径以 `https://www.douyin.com` 为主；直播以 `https://live.douyin.com` 为主。`GET` / `POST` 是现有代码的调用方式。登录与否列是使用条件的归纳，实际可用性取决于平台响应和账号权限。

| 功能 | 方法与路径 | 能得到什么／怎么使用 | 灯塔 TV 现状 |
| --- | --- | --- | --- |
| 推荐视频 | GET `/aweme/v1/web/channel/feed/` | `loadShortVideos(page)` 请求列表，代码映射视频、作者、封面与播放地址；带刷新序号。游客推荐此前设备实测有列表。 | 首页调用第 1 页；未做自动分页或持续补充。 |
| 评论 | GET `https://www.iesdouyin.com/web/api/v2/comment/list/` | 按视频 ID 获取评论正文、昵称、头像、点赞数、回复数、IP 属地；当前实现最多取一页，`total` 是本次解析数量，不是可靠的服务端评论总数。 | 仅有方法，未接 UI。 |
| 时间轴弹幕 | GET `/aweme/v1/web/danmaku/list/`，失败或无结果后尝试 `/aweme/v1/web/danmaku/get_v2/` | 按视频 ID、时长获取弹幕文本和时间偏移；部分视频本来没有弹幕。 | 仅有方法，未接 UI。 |
| 视频搜索 | GET `/aweme/v1/web/general/search/single/` | 关键词、offset、`search_id`、`backtrace` 支持续页；响应可标识 `verify_check`。 | 仅有方法，未接 UI；参考项目曾遇平台校验。 |
| 作者资料 | GET `/aweme/v1/web/user/profile/other/` | 用 `sec_uid` 读取昵称、头像、抖音号、简介、关注/粉丝/获赞数及关注状态。 | 仅有方法，未接 UI。 |
| 作者作品 | GET `/aweme/v1/web/aweme/post/` | 用作者 `sec_uid` 和游标读公开视频；返回 `cursor`、`hasMore`。 | 仅有方法，未接 UI。 |
| 作者喜欢 | GET `/aweme/v1/web/aweme/favorite/` | 读作者公开的喜欢视频，受隐私设置限制；参考 EDwinpzy 的博主侧栏并未开放此页签。 | 仅有方法，未接 UI。 |
| 作者合集 | GET `/aweme/v1/web/mix/list/`、`/aweme/v1/web/mix/aweme/` | 分别读取作者公开合集及合集内视频，包含名称、封面、集数和播放量等可用字段。 | 仅有方法，未接 UI。 |
| 当前账号资料 | GET `/aweme/v1/web/user/profile/self/` | 读取当前登录账号资料；可用于验证登录态。 | 方法存在；登录页检查并保存会话 Cookie，但没有接账号资料页。 |
| 收藏列表 | POST `/aweme/v1/web/aweme/listcollection/` | 登录后分页读取账号收藏。 | 仅有方法，未接 UI。 |
| 收藏／取消收藏 | POST `/aweme/v1/web/aweme/collect/` | 对当前账号执行写操作；需要账号与有效会话，响应必须确认成功。 | 仅有方法，未接 UI，尚未在灯塔 TV 实测。 |
| 稍后观看 | GET `/aweme/v1/web/watchlater/list/`；POST `/aweme/v1/web/watchlater/upsert/`、`/remove/` | 读取账号稍后列表，添加或移除视频。 | 仅有方法，未接 UI，尚未在灯塔 TV 实测。 |
| 观看历史 | GET `/aweme/v1/web/history/read/`；POST `/aweme/v1/web/history/write/` | 读取云端历史或写入观看记录；读取不等于写入或跨端同步已成功。 | 仅有方法，播放器没有接入账号历史。 |
| 播放进度 | POST `/aweme/v1/web/play/progress/` | 向账号写入进度；模型也会从多个可能的历史字段解析远端进度。短视频不保证生成云端进度。 | 仅有方法，播放器没有接入云端进度。 |
| 关注／取消关注 | POST `/aweme/v1/web/commit/follow/user/` | 使用作者 UID 操作；空响应时尝试重新读取作者关注状态确认。 | 仅有方法，未接 UI；参考项目记录冷启动首次操作不稳定。 |
| 直播列表 | GET `https://live.douyin.com/webcast/feed/` | 返回直播间 ID、标题、主播、封面和观看人数文本等。 | 仅有方法，未接 UI。 |
| 进入直播间 | GET `https://live.douyin.com/webcast/room/web/enter/` | 根据直播间 `webRid` 解析直播播放信息。 | 仅有方法，未接 UI；需要另行验证播放器对直播格式的支持。 |

代码依据：[DouyinApi.kt](../app/src/main/java/com/dongpiandi/douyintv/network/DouyinApi.kt)、[DouyinDtos.kt](../app/src/main/java/com/dongpiandi/douyintv/network/DouyinDtos.kt)、[ContentModels.kt](../app/src/main/java/com/dongpiandi/douyintv/model/ContentModels.kt)。

以上表格不是抖音全部接口；它是当前项目已实现并在本轮源码中核对到的范围。其他参考还涉及推荐 `tab/feed`、`module/feed`，关注流、直播关注列表、点赞和搜索的其他入口，需要单独移植和实测。

## 一个视频当前可以拿到哪些信息

参考数据映射在 [DouyinApi.kt 的 mapVideo](../app/src/main/java/com/dongpiandi/douyintv/network/DouyinApi.kt#L1199)：

- 视频：ID、描述、封面、一个或多个播放地址、宽高、时长、点赞数、评论数、可能存在的远端播放进度。
- 作者：昵称、头像、`sec_uid`、`uid`、关注状态。`sec_uid` 可以继续查询作者资料、作品和合集；视频 ID 可以继续查询评论和弹幕。
- 当前映射要求 ID 和可用 HTTPS 播放地址，不满足的条目会被过滤；所以它不是平台响应中所有条目的完整原样展示，图文等内容也不能假定已支持。
- 后续页面要使用上述字段，应让列表和播放器传递完整模型或等价字段，而不是只保留当前 `CardItem` 的五项。

## 参考项目怎样拿数据和处理账号

### EDwinpzy/douyin-tv：灯塔 TV 的直接来源

1. **会话和身份**：设备身份信息由 `DeviceIdentityStore` 维护；需要时请求 `ttwid` 注册。登录页 WebView 打开抖音官方用户页，由用户扫码，读取 WebView Cookie 并通过 Android Keystore 加密保存在设备上。Cookie 是用户凭据，不应写日志或要求用户公开提交。
2. **发请求**：`DouyinApi` 使用 OkHttp，请求前组合网页参数、设备标识、Cookie、User-Agent 和 Referer；`SignedParams` 与 `AbogusSigner` 为对应请求生成签名。某些账号写操作使用 `DouyinWebTransport` 在官方页面上下文发起；另一些路径使用 CSRF 信息与 HTTP 请求。不能把这些参数看成永久稳定的公开契约。
3. **解析**：用 DTO 容忍额外字段，再映射为 `ShortVideo`、`UserProfile`、`VideoPage`、`LiveRoom` 等模型。分页接口保留游标、是否还有更多；搜索保留安全验证状态。
4. **TV 操作**：参考项目进入推荐即播放，上下换视频、左右快进退、OK 暂停，菜单调出顶部导航与视频信息卡；评论和账号／博主主页从右侧打开。播放器部分需结合本项目现有能力适配。
5. **当前移植缺口**：灯塔 TV 创建了 `DouyinWebTransport`，但没有调用其 `attachHost`；后续接收藏、关注等使用该通道的操作前，要先完整核对页面宿主、生命周期和真实账号结果，不能只添加按钮。

依据：[参考项目 README](../../tv-content-research/EDwinpzy__douyin-tv/README.md)、[灯塔登录页](../app/src/main/java/com/dongpiandi/douyintv/LoginActivity.kt)、[会话存储](../app/src/main/java/com/dongpiandi/douyintv/data/SessionStore.kt)、[网页写请求通道](../app/src/main/java/com/dongpiandi/douyintv/network/DouyinWebTransport.kt)。

### Jie009/DouYin-TV：隐藏网页取数，原生播放器播放

隐藏 WebView 加载抖音网页，让网页自己发起请求；注入脚本监听网页的 XHR / fetch 和页面内已有数据，将带 `aweme_list` 的响应交给 Android，再由原生播放器组织队列。项目还包含从用户浏览器导入 Cookie 的方式以及针对部分请求的网页上下文处理。它的优点是复用网页会话和请求环境；代价是 WebView 冷启动、网页结构和资源消耗都要处理。它仍受平台验证和网页变化影响，不应把它理解为所有接口稳定可用。

依据：[FeedHookScripts.java](../../tv-content-research/Jie009__DouYin-TV/app/src/main/java/mulin/tvdy/pump/FeedHookScripts.java)、[FeedRepository.java](../../tv-content-research/Jie009__DouYin-TV/app/src/main/java/mulin/tvdy/data/FeedRepository.java)、[CookieImportHelper.java](../../tv-content-research/Jie009__DouYin-TV/app/src/main/java/mulin/tvdy/auth/CookieImportHelper.java)。

### Amor5207/douyin-tv：更宽的原生接口示例

Java 数据层有推荐、搜索、直播推荐／关注、作者资料与作品、评论、喜欢、收藏、关注信息流、历史和扫码等实现，可用于查阅其他能力的调用路径与数据处理。它的许可证是 GPL-3.0，不能因为源码可见就直接当作 MIT 代码复制进当前项目；功能是否现在可用也需要重测。

依据：[DouyinApi.java](../../tv-content-research/Amor5207__douyin-tv/src/ink/pengfei/douyin/net/DouyinApi.java)、[项目 README](../../tv-content-research/Amor5207__douyin-tv/README.md)。

### 网页壳与其他样本

- [ygtec-org/douyin-tv](../../tv-content-research/ygtec-org__douyin-tv/README.md) 和 [markwaveio/douyin-tv-onn](../../tv-content-research/markwaveio__douyin-tv-onn__archive/README.md)：WebView 展示抖音网页，保留网页会话，并把电视按键适配到网页。后者 README 记录过 Android 14 设备上的播放、切换和登录保持；二维码登录没有稳定实现。
- [mengnanmmw/DouyinTV-Android](../../tv-content-research/mengnanmmw__DouyinTV-Android__archive/README.md)：README 描述直连网页接口、原生播放及手机辅助导入会话，可参考左侧导航与焦点；这些描述本轮未做设备验证。
- [xiaotian89/douyin-tv](../../tv-content-research/xiaotian89__douyin-tv__archive/README.md)：关注直播、作者列表和作品由外部服务支持；需要额外服务器，不能直接视作单 APK 方案。
- [AxTV](../../tv-content-research/polite0803__AxTV__archive/README.md)：只有 README、更新记录和许可说明，未公开应用源码。README 描述了 `module/feed` 等入口、登录和更多 TV 功能，适合作能力线索，不作为源码证据。

## 灯塔 TV 的实际链路

1. [LanternActivity.kt](../app/src/main/java/com/dongpiandi/douyintv/LanternActivity.kt) 首页调用 `loadShortVideos(1)`，只保留 ID、描述、作者、封面和第一个播放地址，按 ID 去重并显示网格。刷新重新读取第一页。
2. 点卡片后将列表保存在内存队列，进入 [TvPlayerActivity.kt](../app/src/main/java/com/dongpiandi/douyintv/TvPlayerActivity.kt)。当前播放器支持上下切换、左右跳转、OK 播放暂停、菜单播放列表；并未调用评论、作者、收藏、历史或直播接口。
3. 播放地址交给 [MediaProxy.kt](../app/src/main/java/com/dongpiandi/douyintv/MediaProxy.kt)，本机转发处理重定向、请求头与 Range，并限制抖音 Cookie 发送范围。
4. 登录页打开平台网页并检测会话 Cookie，但登录完成、个性化推荐、退出与账号同步尚需在当前设备和真实账号上分别验证。

## 建议的验证顺序

1. **推荐与播放**：确认游客首页、登录后推荐、连续翻页、播放首帧／声音／上下切换与地址失效后的表现；保留完整视频字段。
2. **只读信息**：同一个视频验证标题、作者头像、点赞／评论数，再打开评论、作者资料和作品列表；空结果、私密内容与平台验证分别提示。
3. **账号读取**：扫码登录后逐项对比本人资料、收藏、稍后和历史与手机端，检查分页、重启后的会话及退出；不要把本机记录显示成云端记录。
4. **账号写入**：在用户自己的账号上逐项核对收藏、稍后、关注与历史／进度回写，检查失败提示和手机端实际状态；先接通网页写请求宿主和生命周期。
5. **搜索与直播**：搜索遇 `verify_check` 时显示平台限制；直播先验证列表、进房和播放器格式，再考虑实时互动。

## 本轮下载与范围

已有浅克隆位于 `D:\work\as\tv-content-research`，包括 EDwinpzy、Amor5207、Jie009、ygtec-org、ymlyyy、bitstreamcn 等，具体提交可查同目录原有《调研报告》。本轮新增下载了 12 个公开仓库的 `main` 分支源码压缩包并解压为 `__archive` 目录：52Lolita、markwaveio、mengnanmmw、fdwhiusgfkhbvrenih、xiaotian89、jueming0731、ishare2121、polite0803/AxTV，以及 tsukiyo-zero、skydeadpeng、seanshigit、EDwinpzy 的红果相关项目。压缩包目录是下载时的分支快照，不含 Git 历史或可核验的提交号；AxTV 等仓库可能只有发布资料。

GitHub 仓库搜索遇到匿名 API 频率限制，因此这不是全网或全部 GitHub 项目的完整清单。四平台的已有横向调研见 [平台内容与账号复用调研](../../tv-content-research/调研报告.md)。
