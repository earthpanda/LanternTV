package com.dongpiandi.douyintv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.content.Intent
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SeekMode
import com.dongpiandi.douyintv.databinding.ActivityTvPlayerBinding
import com.dongpiandi.douyintv.databinding.ItemPlayerRowBinding
import com.dongpiandi.douyintv.databinding.ItemCommentBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.dongpiandi.douyintv.model.DanmakuMessage

class TvPlayerActivity : DesignPointsActivity(), SurfaceHolder.Callback {
    private lateinit var binding: ActivityTvPlayerBinding
    private var player: AndroidPlayer? = null
    private var proxy: MediaProxy? = null
    private var job: Job? = null
    private var surface: android.view.Surface? = null
    private var snapshot = PlaybackSnapshot()
    private var items = emptyList<CardItem>()
    private var itemIndex = 0
    private var nextRecommendationPage: Int? = null
    private var nextLiveOffset: Long? = null
    private var moreJob: Job? = null
    private var pendingAdvanceId: String? = null
    private var handledEnd = false
    private var activeItem: CardItem? = null
    private var danmakuEnabled = false
    private var danmakuMessages = emptyList<DanmakuMessage>()
    private var lastDanmakuPosition = -1L
    private var danmakuJob: Job? = null
    private var lastProgressSave = 0L
    private var restoreMs = 0L
    private var restored = false
    private var pendingSeekTarget: Long? = null
    private var pendingSeekStartedMs = 0L
    private data class RemoteSeek(val keyCode: Int, val startMs: Long, val originMs: Long, val durationMs: Long)
    private var remoteSeek: RemoteSeek? = null
    private var previewSeekTarget: Long? = null
    private var queuedSeekTarget: Long? = null
    private val handler = Handler(Looper.getMainLooper())
    private val holdDelayMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val updateSeekPreview = object : Runnable {
        override fun run() {
            val gesture = remoteSeek ?: return
            val held = (SystemClock.uptimeMillis() - gesture.startMs - holdDelayMs).coerceAtLeast(0)
            previewSeekTarget = RemoteSeekMath.target(gesture.originMs, gesture.durationMs, gesture.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, held)
            renderPosition()
            handler.postDelayed(this, 33)
        }
    }
    private val commitQueuedSeek = Runnable { submitQueuedSeek() }
    private var hideScheduled = false
    private val hideControls = Runnable { hideScheduled = false; if (snapshot.phase == PlaybackPhase.PLAYING && binding.panel.visibility != View.VISIBLE && !navigationFocused) setControls(false) }
    private var panel = ""
    private var playbackForeground = false
    private var navigationFocused = false
    private var navigationIndex = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PlaybackQueue.items.isEmpty()) { finish(); return }
        items = PlaybackQueue.items.toList(); itemIndex = PlaybackQueue.index
        nextRecommendationPage = PlaybackQueue.nextRecommendationPage
        nextLiveOffset = PlaybackQueue.nextLiveOffset
        binding = ActivityTvPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        (application as DouyinTvApplication).container.webTransport.attachHost(binding.root)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        binding.video.holder.addCallback(this)
        binding.videoFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placePicture() }
        binding.panelList.setNumColumns(1)
        binding.navLive.setOnClickListener { activateNavigation(0) }
        binding.navRecommend.setOnClickListener { activateNavigation(1) }
        binding.navSearch.setOnClickListener { activateNavigation(2) }
        binding.navMine.setOnClickListener { activateNavigation(3) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    panel.isNotEmpty() -> closePanel()
                    remoteSeek != null -> cancelRemoteSeek()
                    navigationFocused -> finish()
                    else -> openNavigation()
                }
            }
        })
        startItem()
    }

    private fun startItem() {
        val item = items.getOrNull(itemIndex) ?: return
        saveProgress()
        activeItem = item
        navigationIndex = if (item.live) 0 else 1
        updateNavigationSelection()
        job?.cancel()
        danmakuJob?.cancel(); danmakuMessages = emptyList(); lastDanmakuPosition = -1
        binding.danmaku.animate().cancel(); binding.danmaku.visibility = View.GONE
        player?.setSurface(null); player?.close(); player = null
        proxy?.close(); proxy = null
        snapshot = PlaybackSnapshot()
        handledEnd = false
        lastProgressSave = 0; restoreMs = 0; restored = false
        cancelRemoteSeek()
        handler.removeCallbacks(commitQueuedSeek)
        queuedSeekTarget = null
        pendingSeekTarget = null
        binding.title.text = item.title.ifBlank { "视频" }
        binding.eyebrow.text = item.video?.let { "@${item.author}   赞 ${it.likeCount} · 评论 ${it.commentCount}   ${formatVideoDuration(it.durationMs)}" } ?: "直播 · ${item.author}"
        binding.status.text = "正在加载"
        setControls(true)
        job = lifecycleScope.launch {
            try {
                val cookie = (application as DouyinTvApplication).container.sessionStore.cookieHeader()
                restoreMs = item.video?.let { video ->
                    maxOf((application as DouyinTvApplication).container.content.localProgress(video.id)?.positionMs ?: 0L, video.remoteProgressMs)
                } ?: 0L
                val mediaUrl = item.liveRoom?.let {
                    (application as DouyinTvApplication).container.content.resolveLive(it).streamUrl
                } ?: item.url
                val bridge = MediaProxy(mediaUrl, Source.DOUYIN, cookie)
                proxy = bridge
                val created = AndroidPlayer.create(applicationContext)
                player = created
                surface?.let { created.setSurface(it) }
                val result = created.loadNetwork(bridge.url)
                if (result is CommandResult.Rejected) { binding.status.text = "无法打开视频：${result.failure.code}"; return@launch }
                created.state.collect { value ->
                    snapshot = value
                    if (value.phase == PlaybackPhase.ENDED && !handledEnd && !item.live) {
                        handledEnd = true
                        changeVideo(1)
                        return@collect
                    }
                    updateKeepScreenOn()
                    if (!restored && value.seekable && value.durationMs != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        restored = true
                        if (restoreMs > 1000 && restoreMs < value.durationMs!! - 3000) created.seekTo(restoreMs, SeekMode.ACCURATE)
                    }
                    if (value.phase == PlaybackPhase.PLAYING) {
                        if (SystemClock.elapsedRealtime() - lastProgressSave >= 5_000) { lastProgressSave = SystemClock.elapsedRealtime(); saveProgress() }
                        updateDanmaku(value.positionMs)
                    }
                    if (value.phase == PlaybackPhase.FAILED) { pendingSeekTarget = null; queuedSeekTarget = null; cancelRemoteSeek(); handler.removeCallbacks(commitQueuedSeek) }
                    val target = pendingSeekTarget
                    if (target != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - pendingSeekStartedMs
                        if (kotlin.math.abs(value.positionMs - target) <= 2000 ||
                            (value.phase == PlaybackPhase.PLAYING && value.positionMs > target && value.positionMs - target <= elapsed + 2000)) {
                            android.util.Log.i("LanternPlayback", "seek completed positionMs=${value.positionMs} targetMs=$target")
                            pendingSeekTarget = null
                            if (queuedSeekTarget != null && remoteSeek == null) handler.post(commitQueuedSeek)
                        } else if (elapsed > 10_000) {
                            android.util.Log.w("LanternPlayback", "seek timed out positionMs=${value.positionMs} targetMs=$target")
                            pendingSeekTarget = null
                            queuedSeekTarget = null
                        }
                    }
                    binding.status.text = when (value.phase) {
                        PlaybackPhase.PLAYING -> if (remoteSeek != null) "松开确认跳转" else if (pendingSeekTarget != null || queuedSeekTarget != null) "正在跳转" else "正在播放"
                        PlaybackPhase.PAUSED -> if (remoteSeek != null) "松开确认跳转" else if (pendingSeekTarget != null || queuedSeekTarget != null) "正在跳转" else "已暂停"
                        PlaybackPhase.FAILED -> "播放失败：${value.failure?.code ?: "未知错误"}"
                        PlaybackPhase.ENDED -> "播放结束"
                        else -> "正在加载"
                    }
                    renderPosition()
                    if (value.phase == PlaybackPhase.FAILED) setControls(true)
                    else if (value.phase == PlaybackPhase.PLAYING && binding.topControls.visibility == View.VISIBLE && !hideScheduled && remoteSeek == null && queuedSeekTarget == null && pendingSeekTarget == null) { hideScheduled = true; handler.postDelayed(hideControls, 5000) }
                    placePicture()
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { binding.status.text = e.message ?: "播放失败"; setControls(true) }
        }
        if (items.size - itemIndex <= 3) loadMoreFeed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (panel.isNotEmpty()) return super.dispatchKeyEvent(event)
        if (navigationFocused) {
            if (event.keyCode !in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) return super.dispatchKeyEvent(event)
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { navigationIndex = (navigationIndex - 1).coerceAtLeast(0); updateNavigationSelection() }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { navigationIndex = (navigationIndex + 1).coerceAtMost(3); updateNavigationSelection() }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { navigationFocused = false; setControls(true) }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> activateNavigation(navigationIndex)
                }
            }
            return true
        }
        val supported = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        if (!supported) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            handleSeekKey(event)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> openPlaylist()
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> changeVideo(-1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> changeVideo(1)
            else -> { setControls(true); if (snapshot.phase == PlaybackPhase.PLAYING) player?.pause() else player?.play() }
        }
        return true
    }
    private fun handleSeekKey(event: KeyEvent) {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (remoteSeek != null || event.repeatCount != 0) return
                setControls(true)
                val duration = snapshot.durationMs?.takeIf { it > 0 }
                if (!snapshot.seekable || duration == null || snapshot.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) {
                    binding.status.text = "当前视频暂不支持快进或快退"
                    return
                }
                handler.removeCallbacks(hideControls); hideScheduled = false
                handler.removeCallbacks(commitQueuedSeek)
                val origin = queuedSeekTarget ?: pendingSeekTarget ?: snapshot.positionMs
                remoteSeek = RemoteSeek(event.keyCode, SystemClock.uptimeMillis(), origin, duration)
                previewSeekTarget = RemoteSeekMath.target(origin, duration, event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, 0)
                binding.status.text = "松开确认跳转"
                renderPosition()
                handler.postDelayed(updateSeekPreview, holdDelayMs)
            }
            KeyEvent.ACTION_UP -> {
                val gesture = remoteSeek ?: return
                if (gesture.keyCode != event.keyCode) return
                handler.removeCallbacks(updateSeekPreview)
                remoteSeek = null
                if (!event.isCanceled) queuedSeekTarget = previewSeekTarget
                previewSeekTarget = null
                renderPosition()
                if (queuedSeekTarget != null) { binding.status.text = "正在跳转"; handler.postDelayed(commitQueuedSeek, 200) }
                else setControls(true)
            }
        }
    }
    private fun submitQueuedSeek() {
        if (pendingSeekTarget != null || remoteSeek != null) return
        val target = queuedSeekTarget ?: return
        queuedSeekTarget = null
        val result = player?.seekTo(target, SeekMode.ACCURATE)
        android.util.Log.i("LanternPlayback", "seek submitted: positionMs=${snapshot.positionMs} targetMs=$target accepted=${result is CommandResult.Accepted}")
        if (result is CommandResult.Accepted) {
            pendingSeekTarget = target
            pendingSeekStartedMs = SystemClock.elapsedRealtime()
            binding.status.text = "正在跳转"
        } else binding.status.text = "当前视频暂不支持快进或快退"
        renderPosition()
    }
    private fun cancelRemoteSeek() {
        handler.removeCallbacks(updateSeekPreview)
        remoteSeek = null
        previewSeekTarget = null
    }
    private fun renderPosition() {
        val duration = snapshot.durationMs
        val displayed = previewSeekTarget ?: queuedSeekTarget ?: pendingSeekTarget ?: snapshot.positionMs
        binding.progress.progress = duration?.takeIf { it > 0 }?.let { ((displayed.toDouble() / it) * 1000).toInt().coerceIn(0, 1000) } ?: 0
        binding.time.text = "${formatTime(displayed)} / ${duration?.let(::formatTime) ?: "--:--"}"
    }
    private fun changeVideo(delta: Int) {
        val target = itemIndex + delta
        if (target !in items.indices) {
            setControls(true)
            if (delta > 0 && (nextRecommendationPage != null || nextLiveOffset != null)) {
                pendingAdvanceId = items.getOrNull(itemIndex)?.id
                binding.status.text = "正在加载更多内容…"
                loadMoreFeed()
            }
            else binding.status.text = if (delta < 0) "已经是第一个视频" else "已经是最后一个视频"
            return
        }
        pendingAdvanceId = null
        itemIndex = target
        startItem()
    }
    private fun loadMoreFeed() {
        if (moreJob?.isActive == true) return
        val page = nextRecommendationPage
        val liveOffset = nextLiveOffset
        if (page == null && liveOffset == null) return
        moreJob = lifecycleScope.launch {
            try {
                val api = (application as DouyinTvApplication).container.content
                val loaded = if (liveOffset != null) {
                    val next = api.liveRoomsPage(liveOffset)
                    nextLiveOffset = next.nextOffset.takeIf { next.hasMore && it > liveOffset }
                    next.rooms.map { CardItem(it.id, it.title, it.ownerName, it.coverUrl, "", liveRoom = it, live = true) }
                } else {
                    val pageNumber = requireNotNull(page)
                    val next = api.recommendations(pageNumber)
                    nextRecommendationPage = if (next.isEmpty()) null else pageNumber + 1
                    next.mapNotNull(::cardForVideo)
                }
                val known = items.mapTo(mutableSetOf()) { it.id }
                val added = loaded.filter { known.add(it.id) }
                items = items + added
                if (pendingAdvanceId != null && items.getOrNull(itemIndex)?.id == pendingAdvanceId && itemIndex + 1 < items.size) {
                    pendingAdvanceId = null
                    itemIndex++
                    startItem()
                } else if (pendingAdvanceId != null) {
                    pendingAdvanceId = null
                    binding.status.text = if (nextRecommendationPage == null && nextLiveOffset == null) "已经是最后一个视频" else "暂时没有新内容，请重试"
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) {
                if (pendingAdvanceId != null) binding.status.text = "内容加载失败，请重试"
                pendingAdvanceId = null
            }
        }
    }
    private fun setControls(visible: Boolean) {
        binding.topControls.visibility = if (visible) View.VISIBLE else View.GONE
        binding.bottomControls.visibility = if (visible) View.VISIBLE else View.GONE
        binding.actionsHint.visibility = if (visible && activeItem?.video != null) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideControls)
        hideScheduled = false
        if (visible && !navigationFocused && snapshot.phase == PlaybackPhase.PLAYING && remoteSeek == null && queuedSeekTarget == null && pendingSeekTarget == null) { hideScheduled = true; handler.postDelayed(hideControls, 5000) }
    }
    private fun openNavigation() {
        navigationFocused = true
        navigationIndex = if (activeItem?.live == true) 0 else 1
        updateNavigationSelection()
        setControls(true)
    }
    private fun updateNavigationSelection() {
        listOf(binding.navLive, binding.navRecommend, binding.navSearch, binding.navMine)
            .forEachIndexed { index, view -> view.isSelected = index == navigationIndex }
    }
    private fun activateNavigation(index: Int) {
        if (index == 1 && activeItem?.live != true) {
            navigationFocused = false
            setControls(false)
            return
        }
        val tab = listOf("live", "recommend", "search", "mine").getOrNull(index) ?: return
        startActivity(Intent(this, LanternActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("open_tab", tab))
        finish()
    }
    private fun openPlaylist() {
        cancelRemoteSeek()
        panel = "list"; handler.removeCallbacks(hideControls); hideScheduled = false
        binding.panel.visibility = View.VISIBLE
        binding.panelTitle.text = "播放列表"
        val item = items[itemIndex]
        val contentActions = if (item.video == null) emptyList() else listOf("查看评论", "作者主页", "收藏", "取消收藏", "稍后观看", "移除稍后观看", "关注作者", "取消关注", if (danmakuEnabled) "关闭弹幕" else "打开弹幕")
        val navigation = listOf("直播广场", "搜索", "我的")
        val actions = contentActions + navigation
        val rows = actions + items.mapIndexed { index, entry ->
            (if (index == itemIndex) "正在播放 · " else "") + entry.title.ifBlank { "视频" }
        }
        binding.panelList.adapter = RowAdapter(rows) { index ->
            if (index < contentActions.size) { handleAction(index, item); return@RowAdapter }
            if (index < actions.size) {
                val tab = listOf("live", "search", "mine")[index - contentActions.size]
                startActivity(Intent(this, LanternActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("open_tab", tab))
                finish(); return@RowAdapter
            }
            closePanel(); val target = index - actions.size
            if (target != itemIndex) { itemIndex = target; startItem() }
        }
        binding.panelList.scrollToPosition(0)
        binding.panelList.post { binding.panelList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
    }
    private fun closePanel() { panel = ""; binding.panel.visibility = View.GONE; setControls(true) }
    private fun handleAction(index: Int, item: CardItem) {
        val video = item.video ?: return
        val container = (application as DouyinTvApplication).container
        when (index) {
            0 -> {
                panel = "comments"; binding.panelTitle.text = "评论"; binding.panelList.adapter = RowAdapter(listOf("正在加载…")) {}
                lifecycleScope.launch {
                    try {
                        val comments = container.content.comments(video.id)
                        if (panel != "comments" || activeItem?.id != item.id) return@launch
                        binding.panelTitle.text = "评论 ${comments.total}"
                        binding.panelList.adapter = if (comments.comments.isEmpty()) RowAdapter(listOf("暂无评论")) {} else CommentAdapter(comments.comments)
                        binding.panelList.post { binding.panelList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { if (panel == "comments") binding.panelList.adapter = RowAdapter(listOf("评论加载失败：${e.message ?: "请重试"}")) {} }
                }
            }
            1 -> {
                if (video.authorSecUid.isBlank()) { android.widget.Toast.makeText(this, "作者信息不可用", android.widget.Toast.LENGTH_SHORT).show(); return }
                closePanel()
                startActivity(Intent(this, AuthorActivity::class.java).putExtra("author_sec_uid", video.authorSecUid))
            }
            8 -> {
                danmakuEnabled = !danmakuEnabled; closePanel()
                if (danmakuEnabled) {
                    danmakuJob?.cancel(); binding.status.text = "正在加载弹幕"
                    danmakuJob = lifecycleScope.launch {
                        try {
                            val messages = container.content.danmaku(video.id, video.durationMs)
                            if (activeItem?.id == item.id) {
                                danmakuMessages = messages; lastDanmakuPosition = snapshot.positionMs - 1
                                android.widget.Toast.makeText(this@TvPlayerActivity, if (messages.isEmpty()) "暂无弹幕" else "弹幕已开启", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { android.widget.Toast.makeText(this@TvPlayerActivity, "弹幕加载失败", android.widget.Toast.LENGTH_SHORT).show() }
                    }
                } else { danmakuJob?.cancel(); binding.danmaku.animate().cancel(); binding.danmaku.visibility = View.GONE }
            }
            else -> {
                if (!container.content.hasSession()) { android.widget.Toast.makeText(this, "请先登录", android.widget.Toast.LENGTH_SHORT).show(); return }
                closePanel(); binding.status.text = "正在处理…"
                lifecycleScope.launch {
                    try {
                        when (index) {
                            2 -> container.content.setFavorite(video.id, true)
                            3 -> container.content.setFavorite(video.id, false)
                            4 -> container.content.setWatchLater(video.id, true)
                            5 -> container.content.setWatchLater(video.id, false)
                            6 -> container.content.setFollow(video.authorUid, video.authorSecUid, true)
                            7 -> container.content.setFollow(video.authorUid, video.authorSecUid, false)
                        }
                        android.widget.Toast.makeText(this@TvPlayerActivity, "操作成功", android.widget.Toast.LENGTH_SHORT).show()
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { android.widget.Toast.makeText(this@TvPlayerActivity, "操作失败：${e.message ?: "请重试"}", android.widget.Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }
    private fun updateDanmaku(position: Long) {
        if (!danmakuEnabled || danmakuMessages.isEmpty()) return
        val previous = lastDanmakuPosition
        lastDanmakuPosition = position
        if (previous < 0 || position < previous || position - previous > 3000 || binding.danmaku.visibility == View.VISIBLE) return
        val next = danmakuMessages.firstOrNull { it.offsetMs in (previous + 1)..position } ?: return
        binding.danmaku.text = next.text
        binding.danmaku.visibility = View.VISIBLE
        binding.danmaku.post {
            binding.danmaku.translationX = binding.danmaku.width.toFloat()
            binding.danmaku.animate().translationX(-binding.root.width.toFloat()).setDuration(9000).withEndAction { binding.danmaku.visibility = View.GONE }.start()
        }
    }
    private fun saveProgress() {
        val video = activeItem?.video ?: return
        val position = snapshot.positionMs
        val duration = snapshot.durationMs ?: video.durationMs
        if (duration <= 0 || position <= 0) return
        val container = (application as DouyinTvApplication).container
        lifecycleScope.launch { container.content.saveLocalProgress(video.id, position, duration) }
    }
    private fun placePicture() {
        val ratio = snapshot.mediaInfo?.displayAspectRatio?.toFloat()?.takeIf { it.isFinite() && it > 0 } ?: return
        val w = binding.videoFrame.width; val h = binding.videoFrame.height
        if (w <= 0 || h <= 0) return
        val width: Int; val height: Int
        if (w.toFloat() / h > ratio) { height = h; width = (h * ratio).toInt() } else { width = w; height = (w / ratio).toInt() }
        val old = binding.video.layoutParams as FrameLayout.LayoutParams
        if (old.width != width || old.height != height) { old.width = width; old.height = height; binding.video.layoutParams = old }
    }
    override fun surfaceCreated(holder: SurfaceHolder) { surface = holder.surface; player?.setSurface(holder.surface) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) { surface = null; player?.setSurface(null) }
    private fun updateKeepScreenOn() {
        val keep = playbackForeground && snapshot.phase in setOf(PlaybackPhase.PREPARING, PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)
        if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onStart() { super.onStart(); playbackForeground = true; updateKeepScreenOn() }
    override fun onStop() { playbackForeground = false; updateKeepScreenOn(); saveProgress(); handler.removeCallbacks(hideControls); handler.removeCallbacks(commitQueuedSeek); cancelRemoteSeek(); queuedSeekTarget = null; player?.pause(); super.onStop() }
    override fun onDestroy() { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); job?.cancel(); player?.setSurface(null); player?.close(); player = null; proxy?.close(); proxy = null; handler.removeCallbacksAndMessages(null); super.onDestroy() }
}

private class CommentAdapter(private val data: List<com.dongpiandi.douyintv.model.ShortComment>) : RecyclerView.Adapter<CommentAdapter.Holder>() {
    class Holder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemCommentBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun getItemCount() = data.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val comment = data[position]
        holder.binding.author.text = "${comment.nickname}  ·  赞 ${comment.likeCount}"
        holder.binding.content.text = comment.text
    }
}

private class RowAdapter(private val data: List<String>, private val onClick: (Int) -> Unit) : RecyclerView.Adapter<RowAdapter.Holder>() {
    class Holder(val binding: ItemPlayerRowBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemPlayerRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun getItemCount() = data.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.binding.root.text = data[position]
        holder.binding.root.setOnClickListener { holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(onClick) }
    }
}

private fun formatTime(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

