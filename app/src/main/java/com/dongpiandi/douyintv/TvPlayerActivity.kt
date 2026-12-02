package com.dongpiandi.douyintv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.content.Intent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import com.bumptech.glide.Glide
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackErrorCode
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SeekMode
import com.dongpiandi.douyintv.databinding.ActivityTvPlayerBinding
import com.dongpiandi.douyintv.databinding.ItemPlayerRowBinding
import com.dongpiandi.douyintv.databinding.ItemCommentBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import com.dongpiandi.douyintv.model.DanmakuMessage
import com.dongpiandi.douyintv.data.PlaybackPreferences

class TvPlayerActivity : DesignPointsActivity(), SurfaceHolder.Callback {
    private lateinit var binding: ActivityTvPlayerBinding
    private var player: AndroidPlayer? = null
    private var proxy: MediaProxy? = null
    private var job: Job? = null
    private var surface: android.view.Surface? = null
    private var snapshot = PlaybackSnapshot()
    private var items = emptyList<CardItem>()
    private var itemIndex = 0
    private val playbackData by lazy {
        ViewModelProvider(this, viewModelFactory {
            initializer {
                PlaybackDataViewModel(
                    (application as DouyinTvApplication).container.content,
                    PlaybackQueue.homeFeed,
                    PlaybackQueue.items,
                    PlaybackQueue.index,
                )
            }
        })[PlaybackDataViewModel::class.java]
    }
    private val homeFeed get() = playbackData.homeFeed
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
    private val hideControls = Runnable { hideScheduled = false; if (snapshot.phase == PlaybackPhase.PLAYING && binding.panel.visibility != View.VISIBLE) setControls(false) }
    private var panel = ""
    private var playbackForeground = false
    private var warmupJob: Job? = null
    private var warmup: PlaybackWarmup? = null
    private var playbackGeneration = 0L
    private var warmupScheduled = false
    private var warmupDirection = 1
    // Keep dual-decoder warmup available for later; diagnose the single-player path first.
    private var standbyDecoderEnabled = false
    private var activeStandby = false
    private data class StopWait(val player: AndroidPlayer, val completion: Deferred<Boolean>)
    private var stopWait: StopWait? = null
    private lateinit var playbackPreferences: PlaybackPreferences
    private var speedApplied = false

    private fun controlActions(): List<View> = listOf(binding.actionNext, binding.actionComments, binding.actionAuthor, binding.actionDanmaku)
    private fun controlsHaveFocus() = binding.playIndicator.hasFocus() || controlActions().any { it.hasFocus() }
    private var lastFocusedAction: View? = null

    private fun retirePlayer(target: AndroidPlayer): StopWait {
        stopWait?.takeIf { it.player === target }?.let { return it }
        target.setSurface(null)
        target.close()
        return StopWait(target, lifecycleScope.async {
            target.awaitReleased()
            if (player === target) player = null
            true
        }).also { stopWait = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (playbackData.items.isEmpty()) { finish(); return }
        items = playbackData.items
        itemIndex = playbackData.index
        PlaybackQueue.items = emptyList()
        PlaybackQueue.homeFeed = null
        binding = ActivityTvPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        playbackPreferences = PlaybackPreferences(this)
        danmakuEnabled = playbackPreferences.danmakuEnabled
        applyDanmakuAppearance()
        (application as DouyinTvApplication).container.webTransport.attachHost(binding.root)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        binding.video.holder.addCallback(this)
        binding.videoFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placePicture() }
        binding.panelList.setNumColumns(1)
        binding.root.requestFocus()
        controlActions().forEach { view ->
            val textView = view as android.widget.TextView
            val icons = textView.compoundDrawablesRelative
            icons.forEach { drawable ->
                drawable?.setBounds(0, 0, resources.designPoints(27f), resources.designPoints(27f))
            }
            textView.setCompoundDrawablesRelative(icons[0], icons[1], icons[2], icons[3])
            view.setOnFocusChangeListener { _, focused ->
                if (focused) { lastFocusedAction = view; handler.removeCallbacks(hideControls); hideScheduled = false }
            }
        }
        binding.playIndicator.setOnFocusChangeListener { _, focused ->
            if (focused) { handler.removeCallbacks(hideControls); hideScheduled = false }
        }
        configurePlaybackTouch()
        binding.playIndicator.setOnClickListener { togglePlayback() }
        binding.actionNext.setOnClickListener { binding.root.requestFocus(); changeVideo(1) }
        binding.actionComments.setOnClickListener { activeItem?.let { handleAction(0, it) } }
        binding.actionAuthor.setOnClickListener { activeItem?.let { handleAction(1, it) } }
        binding.actionDanmaku.setOnClickListener { activeItem?.let { handleAction(8, it) } }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    panel == "choices" -> openActions()
                    panel.isNotEmpty() -> closePanel()
                    remoteSeek != null -> cancelRemoteSeek()
                    binding.bottomControls.visibility == View.VISIBLE -> setControls(false)
                    else -> finish()
                }
            }
        })
        startItem()
        homeFeed?.let { feed ->
            lifecycleScope.launch {
                feed.state.collect { page ->
                    if (page.section == playbackData.homeSection) renderQueuePage(page)
                }
            }
        }
    }

    private fun startItem() {
        val item = items.getOrNull(itemIndex) ?: return
        val generation = ++playbackGeneration
        val startedAt = SystemClock.elapsedRealtime()
        val nextCandidate = warmup?.takeIf { it.itemId == item.id }
        val wasWarmed = nextCandidate?.warmed == true
        saveProgress()
        activeItem = item
        job?.cancel()
        danmakuJob?.cancel(); danmakuMessages = emptyList(); lastDanmakuPosition = -1
        binding.danmaku.animate().cancel(); binding.danmaku.visibility = View.GONE
        val previousPlayer = player
        if (activeStandby && previousPlayer?.state?.value?.failure?.code == PlaybackErrorCode.OUTPUT_FAILED) {
            standbyDecoderEnabled = false
        }
        // A Surface must not have two active producers. Detach the old player before
        // giving it to the prepared one; restore it if the handoff is rejected.
        val handoff = surface != null && nextCandidate?.hasPreparedPlayer == true
        if (handoff) {
            stopWait?.completion?.cancel(); stopWait = null
            previousPlayer?.stop()
            previousPlayer?.setSurface(null)
        } else if (previousPlayer?.state?.value?.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)) {
            previousPlayer?.pause()
        }
        val preparedPlayer = nextCandidate?.takePreparedPlayer(surface)
        if (handoff && preparedPlayer == null) surface?.let { previousPlayer?.setSurface(it) }
        val promotePrefetch = nextCandidate != null && !standbyDecoderEnabled
        if (promotePrefetch) nextCandidate?.promoteRequest() else warmupJob?.cancel()
        warmupJob = null
        val preparedBridge = warmup?.let { candidate ->
            if (candidate.itemId == item.id) candidate.bridge else { candidate.close(); null }
        }
        warmup = null
        warmupScheduled = false
        speedApplied = false
        if (preparedPlayer != null) {
            previousPlayer?.close()
            player = preparedPlayer
        }
        activeStandby = preparedPlayer != null
        // loadNetwork replaces the old source on the same SDK session. Do not stop,
        // time out and create a second graphics context while teardown is still running.
        val previousStop = if (preparedPlayer == null && previousPlayer != null) stopWait?.takeIf { it.player === previousPlayer } else null
        android.util.Log.i("LanternPlayback", "switch handoff elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${preparedPlayer != null}")
        proxy?.close(); proxy = null
        snapshot = PlaybackSnapshot()
        handledEnd = false
        lastProgressSave = 0; restoreMs = 0; restored = false
        cancelRemoteSeek()
        handler.removeCallbacks(commitQueuedSeek)
        queuedSeekTarget = null
        pendingSeekTarget = null
        binding.videoCover.visibility = View.VISIBLE
        Glide.with(binding.videoCover).clear(binding.videoCover)
        binding.videoCover.setImageDrawable(null)
        if (!item.cover.isNullOrBlank()) Glide.with(binding.videoCover).load(item.cover).fitCenter().dontAnimate().into(binding.videoCover)
        binding.title.text = item.title.ifBlank { "视频" }
        binding.eyebrow.text = item.video?.let { "@${item.author}   赞 ${it.likeCount} · 评论 ${it.commentCount}   ${formatVideoDuration(it.durationMs)}" } ?: "直播 · ${item.author}"
        listOf(binding.actionComments, binding.actionDanmaku).forEach { it.visibility = if (item.video != null) View.VISIBLE else View.GONE }
        binding.actionAuthor.visibility = if (item.video?.authorSecUid?.isNotBlank() == true) View.VISIBLE else View.GONE
        binding.actionDanmaku.text = if (danmakuEnabled) "弹幕：开" else "弹幕：关"
        if (danmakuEnabled && item.video != null) loadDanmaku(item)
        binding.status.text = "正在加载"
        setControls(false)
        job = lifecycleScope.launch {
            try {
                if (previousStop != null && kotlinx.coroutines.withTimeoutOrNull(4_000) { previousStop.completion.await() } != true) {
                    binding.status.text = "播放器仍在释放，请稍后重试"
                    setControls(true)
                    return@launch
                }
                if (stopWait === previousStop) stopWait = null
                val cookie = (application as DouyinTvApplication).container.sessionStore.cookieHeader()
                restoreMs = item.video?.let { video ->
                    playbackData.resumePosition(video)
                } ?: 0L
                android.util.Log.i("LanternPlayback", "switch prepared elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${preparedPlayer != null} restore=${restoreMs > 1000}")
                val urls = (listOf(item.url) + item.video?.playUrls.orEmpty()).filter { it.isNotBlank() }.distinct()
                var retries = 0
                var outputFallback = false
                var lastPosition = restoreMs
                while (true) {
                val mediaUrl = item.liveRoom?.let {
                    playbackData.resolveLive(it).streamUrl
                } ?: urls.takeIf { it.isNotEmpty() }?.let { it[retries % it.size] } ?: item.url
                val bridge = if (retries == 0 && !outputFallback && item.liveRoom == null && preparedBridge != null) preparedBridge else MediaProxy(mediaUrl, Source.DOUYIN, cookie)
                proxy = bridge
                var created = player ?: AndroidPlayer.create(applicationContext).also {
                    player = it
                    surface?.let(it::setSurface)
                }
                var result = if (retries == 0 && created === preparedPlayer) created.play() else created.loadNetwork(bridge.url)
                android.util.Log.i("LanternPlayback", "switch command elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${created === preparedPlayer} accepted=${result !is CommandResult.Rejected}")
                if (result is CommandResult.Rejected && created === preparedPlayer) {
                    standbyDecoderEnabled = false
                    val release = retirePlayer(created)
                    if (kotlinx.coroutines.withTimeoutOrNull(4_000) { release.completion.await() } != true) {
                        binding.status.text = "播放器仍在释放，请稍后重试"; setControls(true); return@launch
                    }
                    if (stopWait === release) stopWait = null
                    created = AndroidPlayer.create(applicationContext).also { player = it; surface?.let(it::setSurface) }
                    result = created.loadNetwork(bridge.url)
                }
                if (result is CommandResult.Rejected) { binding.status.text = "无法打开视频：${result.failure.code}"; setControls(true); return@launch }
                if (!item.live && !warmupScheduled) {
                    warmupScheduled = true
                    scheduleNextWarmup(generation)
                }
                val failure = created.state.first { value ->
                    if (value.phase == PlaybackPhase.PLAYING && (restored || restoreMs <= 1000)) {
                        if (restoreMs <= 1000 || value.positionMs >= restoreMs - 2000) {
                            lastPosition = value.positionMs
                            restoreMs = 0
                        }
                    }
                    snapshot = value
                    if (value.phase == PlaybackPhase.PLAYING && binding.videoCover.visibility == View.VISIBLE) {
                        binding.videoCover.visibility = View.GONE
                        android.util.Log.i("LanternPlayback", "playing elapsedMs=${SystemClock.elapsedRealtime() - startedAt} warmed=$wasWarmed standby=${created === preparedPlayer}")
                    }
                    if (value.phase == PlaybackPhase.PLAYING && !warmupScheduled) {
                        warmupScheduled = true
                        scheduleNextWarmup(generation)
                    }
                    if (!item.live && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED) && !speedApplied) {
                        speedApplied = true
                        created.setSpeed(playbackPreferences.speed.toDouble())
                    }
                    val playing = value.phase == PlaybackPhase.PLAYING
                    binding.playIndicator.setImageResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play)
                    binding.playIndicator.contentDescription = getString(if (playing) R.string.player_pause else R.string.player_play)
                    if (value.phase == PlaybackPhase.ENDED && !handledEnd && !item.live) {
                        handledEnd = true
                        if (playbackPreferences.autoNext) { changeVideo(1); return@first false }
                        setControls(true)
                    }
                    updateKeepScreenOn()
                    if (!restored && value.seekable && value.durationMs != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        restored = true
                        if (restoreMs > 1000 && restoreMs < value.durationMs!! - 3000) created.seekTo(restoreMs, SeekMode.ACCURATE)
                        else restoreMs = 0
                    }
                    if (value.phase == PlaybackPhase.PLAYING) {
                        if (restoreMs <= 1000 && SystemClock.elapsedRealtime() - lastProgressSave >= 5_000) { lastProgressSave = SystemClock.elapsedRealtime(); saveProgress() }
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
                        PlaybackPhase.FAILED -> "播放失败：${value.failure?.code ?: "未知错误"}，按确认重试"
                        PlaybackPhase.ENDED -> "播放结束"
                        else -> "正在加载"
                    }
                    renderPosition()
                    if (value.phase == PlaybackPhase.FAILED) setControls(true)
                    else if (value.phase == PlaybackPhase.PLAYING && binding.bottomControls.visibility == View.VISIBLE && !controlsHaveFocus() && !hideScheduled && remoteSeek == null && queuedSeekTarget == null && pendingSeekTarget == null) { hideScheduled = true; handler.postDelayed(hideControls, 5000) }
                    placePicture()
                    value.phase == PlaybackPhase.FAILED
                }
                val code = failure.failure?.code
                android.util.Log.w("LanternPlayback", "playback failed code=$code positionMs=$lastPosition retry=$retries")
                if (!outputFallback && code == PlaybackErrorCode.OUTPUT_FAILED) {
                    // Reopen the same media after a renderer failure, not the next URL.
                    standbyDecoderEnabled = false
                    warmupJob?.cancel(); warmupJob = null
                    warmup?.close(); warmup = null
                    warmupScheduled = false
                    val release = retirePlayer(created)
                    if (kotlinx.coroutines.withTimeoutOrNull(4_000) { release.completion.await() } != true) {
                        binding.status.text = "播放器仍在释放，请稍后重试"; setControls(true); break
                    }
                    if (stopWait === release) stopWait = null
                    proxy?.close(); proxy = null
                    outputFallback = true
                    android.util.Log.i("LanternPlayback", "reopen source after output failure sourceAttempt=$retries")
                    speedApplied = false
                    restoreMs = lastPosition
                    restored = false
                    binding.videoCover.visibility = View.VISIBLE
                    binding.status.text = "正在重新加载"
                    setControls(false)
                    continue
                }
                if (code != PlaybackErrorCode.SOURCE_IO || retries >= 2) break
                retries++
                speedApplied = false
                proxy?.close(); proxy = null
                val release = retirePlayer(created)
                if (kotlinx.coroutines.withTimeoutOrNull(4_000) { release.completion.await() } != true) {
                    binding.status.text = "播放器仍在释放，请稍后重试"; setControls(true); break
                }
                if (stopWait === release) stopWait = null
                restoreMs = lastPosition
                restored = false
                binding.status.text = "连接中断，正在重试（$retries/2）"
                setControls(true)
                delay(retries * 1000L)
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { binding.status.text = e.message ?: "播放失败"; setControls(true) }
            finally { if (proxy !== preparedBridge) preparedBridge?.close() }
        }
        if (items.size - itemIndex <= VIDEO_GRID_COLUMNS * 2) homeFeed?.requestMore(itemIndex)
    }

    private fun scheduleNextWarmup(generation: Long) {
        warmupJob?.cancel()
        warmupJob = lifecycleScope.launch {
            // Prepare the next prefix in parallel with the current video's startup.
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
            if (generation != playbackGeneration || !playbackForeground) return@launch
            val next = items.getOrNull(itemIndex + warmupDirection) ?: return@launch
            if (next.live || next.url.isBlank()) return@launch
            val cookie = (application as DouyinTvApplication).container.sessionStore.cookieHeader()
            val candidate = PlaybackWarmup(next.id, MediaProxy(next.url, Source.DOUYIN, cookie))
            warmup?.close()
            warmup = candidate
            try {
                // A prepared decoder already fetches its own media. Do not make it wait for
                // a separate probe whose body is discarded; use that probe only as fallback.
                val prepared = standbyDecoderEnabled && candidate.prepareDecoder(applicationContext)
                if (!prepared && generation == playbackGeneration && playbackForeground) candidate.warm()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) {
                if (warmup === candidate) { warmup = null; candidate.close() }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (panel.isNotEmpty()) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_SETTINGS) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) closePanel()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        val controlsVisible = binding.bottomControls.visibility == View.VISIBLE
        val actionsFocused = controlActions().any { it.hasFocus() }
        val playFocused = binding.playIndicator.hasFocus()
        if (controlsVisible && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && !playFocused) binding.playIndicator.requestFocus()
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !actionsFocused) {
                    (lastFocusedAction?.takeIf { it.visibility == View.VISIBLE } ?: binding.actionNext).requestFocus()
                }
            }
            return true
        }
        if (actionsFocused && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            return super.dispatchKeyEvent(event)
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
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> openActions()
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> changeVideo(-1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> changeVideo(1)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                showPlaybackControls()
                togglePlayback()
            }
            else -> {
                showPlaybackControls()
                if (controlsVisible) togglePlayback()
            }
        }
        return true
    }
    private fun handleSeekKey(event: KeyEvent) {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (remoteSeek != null || event.repeatCount != 0) return
                showPlaybackControls()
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
            if (delta > 0 && homeFeed?.state?.value?.hasMore == true) {
                pendingAdvanceId = items.getOrNull(itemIndex)?.id
                binding.status.text = "正在加载更多内容…"
                homeFeed?.requestMore(itemIndex)
            }
            else binding.status.text = if (delta < 0) "已经是第一个视频" else "已经是最后一个视频"
            return
        }
        pendingAdvanceId = null
        warmupDirection = if (delta < 0) -1 else 1
        itemIndex = target
        playbackData.index = itemIndex
        startItem()
    }
    private fun renderQueuePage(page: HomePageState) {
        if (page.cards === items) return finishPendingAdvance(page)
        if (page.cards.getOrNull(itemIndex)?.id != items.getOrNull(itemIndex)?.id) return
        items = page.cards
        playbackData.items = items
        if (warmup == null && itemIndex + 1 < items.size && snapshot.phase == PlaybackPhase.PLAYING) {
            scheduleNextWarmup(playbackGeneration)
        }
        finishPendingAdvance(page)
    }

    private fun finishPendingAdvance(page: HomePageState) {
        if (pendingAdvanceId == null) return
        if (items.getOrNull(itemIndex)?.id == pendingAdvanceId && itemIndex + 1 < items.size) {
            changeVideo(1)
        } else if (!page.loading) {
            pendingAdvanceId = null
            binding.status.text = when {
                page.error != null -> "内容加载失败，请重试"
                !page.hasMore -> "已经是最后一个视频"
                else -> "暂时没有新内容，请重试"
            }
        }
    }
    private fun setControls(visible: Boolean) {
        if (!visible && controlsHaveFocus()) binding.root.requestFocus()
        binding.bottomControls.visibility = if (visible) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideControls)
        hideScheduled = false
        if (visible && !controlsHaveFocus() && snapshot.phase == PlaybackPhase.PLAYING && remoteSeek == null && queuedSeekTarget == null && pendingSeekTarget == null) { hideScheduled = true; handler.postDelayed(hideControls, 5000) }
    }
    private fun configurePlaybackTouch() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val swipeDistance = maxOf(touchSlop * 3f, resources.designPoints(48f).toFloat())
        var downX = 0f
        var downY = 0f
        var tracking = false
        var canSwipe = false
        var moved = false
        binding.root.setOnClickListener {
            if (panel.isEmpty()) {
                if (binding.bottomControls.visibility == View.VISIBLE) setControls(false)
                else showPlaybackControls()
            }
        }
        binding.root.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    tracking = panel.isEmpty()
                    canSwipe = binding.bottomControls.visibility != View.VISIBLE
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    moved = moved || kotlin.math.abs(event.x - downX) > touchSlop ||
                        kotlin.math.abs(event.y - downY) > touchSlop
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tracking = false
                MotionEvent.ACTION_UP -> {
                    if (tracking && panel.isEmpty()) {
                        val dx = kotlin.math.abs(event.x - downX)
                        val dy = event.y - downY
                        if (canSwipe && binding.bottomControls.visibility != View.VISIBLE &&
                            kotlin.math.abs(dy) >= swipeDistance && kotlin.math.abs(dy) > dx
                        ) {
                            changeVideo(if (dy < 0) 1 else -1)
                        } else if (!moved && dx <= touchSlop && kotlin.math.abs(dy) <= touchSlop) {
                            view.performClick()
                        }
                    }
                    tracking = false
                }
            }
            true
        }
    }
    private fun showPlaybackControls() {
        setControls(true)
        binding.playIndicator.requestFocus()
    }
    private fun togglePlayback() {
        when (snapshot.phase) {
            PlaybackPhase.FAILED, PlaybackPhase.ENDED -> startItem()
            PlaybackPhase.PLAYING -> player?.pause()
            else -> player?.play()
        }
    }
    private fun openActions() {
        cancelRemoteSeek()
        panel = "actions"; handler.removeCallbacks(hideControls); hideScheduled = false
        binding.panel.visibility = View.VISIBLE
        binding.panelTitle.text = "操作"
        val item = items[itemIndex]
        val actions: List<Pair<String, () -> Unit>> = if (item.video == null) emptyList() else buildList {
            add("查看评论" to { handleAction(0, item) })
            if (item.video.authorSecUid.isNotBlank()) add("作者主页" to { handleAction(1, item) })
            add("自动连播：${if (playbackPreferences.autoNext) "开" else "关"}" to {
                playbackPreferences.autoNext = !playbackPreferences.autoNext; openActions()
            })
            add("播放倍速：${formatSpeed(playbackPreferences.speed)}" to { openSpeedChoices() })
            add("弹幕显示：${if (danmakuEnabled) "开" else "关"}" to { handleAction(8, item); openActions() })
            add("弹幕速度：${listOf("慢", "标准", "快")[playbackPreferences.danmakuSpeed]}" to {
                openChoices("弹幕速度", listOf("慢", "标准", "快"), playbackPreferences.danmakuSpeed) { playbackPreferences.danmakuSpeed = it; openActions() }
            })
            add("弹幕字号：${listOf("小", "标准", "大")[playbackPreferences.danmakuSize]}" to {
                openChoices("弹幕字号", listOf("小", "标准", "大"), playbackPreferences.danmakuSize) { playbackPreferences.danmakuSize = it; applyDanmakuAppearance(); openActions() }
            })
            add("弹幕不透明度：${listOf("40%", "70%", "100%")[playbackPreferences.danmakuOpacity]}" to {
                openChoices("弹幕不透明度", listOf("40%", "70%", "100%"), playbackPreferences.danmakuOpacity) { playbackPreferences.danmakuOpacity = it; applyDanmakuAppearance(); openActions() }
            })
        }
        binding.panelList.adapter = RowAdapter(actions.map { it.first }.ifEmpty { listOf("当前直播暂无可用操作") }) { index -> actions.getOrNull(index)?.second?.invoke() }
        binding.panelList.scrollToPosition(0)
        binding.panelList.post { binding.panelList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
    }
    private fun openChoices(title: String, options: List<String>, current: Int, onSelect: (Int) -> Unit) {
        panel = "choices"
        binding.panelTitle.text = title
        binding.panelList.adapter = RowAdapter(options.mapIndexed { index, label -> if (index == current) "$label  ✓" else label }, onSelect)
        val selected = current.coerceIn(0, options.lastIndex)
        binding.panelList.scrollToPosition(selected)
        binding.panelList.post { binding.panelList.findViewHolderForAdapterPosition(selected)?.itemView?.requestFocus() }
    }
    private fun openSpeedChoices() {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val selected = speeds.indexOf(playbackPreferences.speed).coerceAtLeast(0)
        openChoices("播放倍速", speeds.map(::formatSpeed), selected) { index ->
            val target = speeds[index]
            val currentPlayer = player
            if (currentPlayer == null || currentPlayer.setSpeed(target.toDouble()) is CommandResult.Rejected) {
                android.widget.Toast.makeText(this, "当前视频暂不支持切换倍速", android.widget.Toast.LENGTH_SHORT).show()
                return@openChoices
            }
            lifecycleScope.launch {
                val generation = currentPlayer.state.value.generation
                val confirmed = kotlinx.coroutines.withTimeoutOrNull(4_000) {
                    currentPlayer.state.first { it.generation == generation && kotlin.math.abs(it.speed - target) < 0.01 }
                }
                if (player !== currentPlayer || currentPlayer.state.value.generation != generation) return@launch
                if (confirmed != null) playbackPreferences.speed = target
                else android.widget.Toast.makeText(this@TvPlayerActivity, "倍速切换未确认", android.widget.Toast.LENGTH_SHORT).show()
                if (panel == "choices") openActions()
            }
        }
    }
    private fun formatSpeed(value: Float): String = if (value == 1f) "1.0x" else "${value}x"
    private fun applyDanmakuAppearance() {
        binding.danmaku.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PT, listOf(26f, 32f, 40f)[playbackPreferences.danmakuSize])
        binding.danmaku.alpha = listOf(0.4f, 0.7f, 1f)[playbackPreferences.danmakuOpacity]
    }
    private fun closePanel() { panel = ""; binding.panel.visibility = View.GONE; binding.root.requestFocus(); setControls(true) }
    private fun handleAction(index: Int, item: CardItem) {
        val video = item.video ?: return
        when (index) {
            0 -> {
                panel = "comments"; binding.panel.visibility = View.VISIBLE; handler.removeCallbacks(hideControls); hideScheduled = false; binding.panelTitle.text = "评论"; binding.panelList.adapter = RowAdapter(listOf("正在加载…")) {}
                lifecycleScope.launch {
                    try {
                        val comments = playbackData.comments(video.id)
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
                danmakuEnabled = !danmakuEnabled
                playbackPreferences.danmakuEnabled = danmakuEnabled
                binding.actionDanmaku.text = if (danmakuEnabled) "弹幕：开" else "弹幕：关"
                if (danmakuEnabled) {
                    loadDanmaku(item)
                } else { danmakuJob?.cancel(); binding.danmaku.animate().cancel(); binding.danmaku.visibility = View.GONE }
            }
        }
    }
    private fun loadDanmaku(item: CardItem) {
        val video = item.video ?: return
        danmakuJob?.cancel()
        danmakuJob = lifecycleScope.launch {
            try {
                val messages = playbackData.danmaku(video.id, video.durationMs)
                if (activeItem?.id == item.id && danmakuEnabled) {
                    danmakuMessages = messages; lastDanmakuPosition = snapshot.positionMs - 1
                    if (messages.isEmpty()) android.widget.Toast.makeText(this@TvPlayerActivity, "暂无弹幕", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (activeItem?.id == item.id) {
                    danmakuEnabled = false; binding.actionDanmaku.text = "弹幕：关"
                    android.widget.Toast.makeText(this@TvPlayerActivity, "弹幕加载失败", android.widget.Toast.LENGTH_SHORT).show()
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
            val duration = listOf(13_000L, 9_000L, 6_000L)[playbackPreferences.danmakuSpeed]
            binding.danmaku.animate().translationX(-binding.root.width.toFloat()).setDuration(duration).withEndAction { binding.danmaku.visibility = View.GONE }.start()
        }
    }
    private fun saveProgress() {
        val video = activeItem?.video ?: return
        val position = snapshot.positionMs
        val duration = snapshot.durationMs ?: video.durationMs
        if (duration <= 0 || position <= 0) return
        lifecycleScope.launch { playbackData.saveProgress(video.id, position, duration) }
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
    override fun onPause() {
        super.onPause()
    }
    override fun onStart() { super.onStart(); playbackForeground = true; updateKeepScreenOn() }
    override fun onStop() { playbackForeground = false; warmupJob?.cancel(); warmupJob = null; warmup?.close(); warmup = null; updateKeepScreenOn(); saveProgress(); handler.removeCallbacks(hideControls); handler.removeCallbacks(commitQueuedSeek); cancelRemoteSeek(); queuedSeekTarget = null; player?.pause(); super.onStop() }
    override fun onDestroy() { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); warmupJob?.cancel(); warmup?.close(); warmup = null; job?.cancel(); player?.setSurface(null); player?.close(); player = null; proxy?.close(); proxy = null; handler.removeCallbacksAndMessages(null); super.onDestroy() }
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

