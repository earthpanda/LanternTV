package com.dongpiandi.douyintv

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.dongpiandi.douyintv.databinding.ActivityLanternBinding
import com.dongpiandi.douyintv.databinding.ItemVideoCardBinding
import com.dongpiandi.douyintv.databinding.ItemAccountVideoBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.dongpiandi.douyintv.model.ShortVideo
import com.dongpiandi.douyintv.model.LiveRoom
import com.dongpiandi.douyintv.network.DouyinSessionExpiredException

internal enum class Source(val label: String) { DOUYIN("抖音") }
internal data class CardItem(val id: String, val title: String, val author: String, val cover: String?, val url: String,
    val video: ShortVideo? = null, val liveRoom: LiveRoom? = null, val live: Boolean = false)
internal object PlaybackQueue {
    var items = emptyList<CardItem>()
    var index = 0
    var source = Source.DOUYIN
    var nextRecommendationPage: Int? = null
    var nextLiveOffset: Long? = null
}

class LanternActivity : DesignPointsActivity() {
    private lateinit var binding: ActivityLanternBinding
    private lateinit var accountLoginPanel: AccountLoginPanel
    private var loadJob: Job? = null
    private var profileJob: Job? = null
    private var accountSelected = false
    private var cards = emptyList<CardItem>()
    private var openRecommendationOnFirstLoad = true
    private val adapter = VideoAdapter(::playCard)
    private val accountAdapter = AccountVideoAdapter(::playCard)
    private fun playCard(index: Int) {
        PlaybackQueue.items = cards
        PlaybackQueue.index = index
        PlaybackQueue.nextRecommendationPage = if (section == Section.RECOMMEND && hasMore) recommendationPage else null
        PlaybackQueue.nextLiveOffset = if (section == Section.LIVE && hasMore) cursor else null
        if (cards.getOrNull(index) == null) return
        startActivity(Intent(this, TvPlayerActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLanternBinding.inflate(layoutInflater)
        setContentView(binding.root)
        accountLoginPanel = AccountLoginPanel(
            binding.accountLogin,
            (application as DouyinTvApplication).container.sessionStore,
            onSignedIn = {
                binding.mine.requestFocus()
                refreshAccount()
            },
            onActionHidden = { binding.mine.requestFocus() },
        )
        PageLoadingIndicator(this, binding.status)
        binding.list.configureContentGrid()
        binding.list.adapter = adapter
        binding.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || !hasMore || cards.isEmpty()) return
                val last = (0 until recyclerView.childCount).maxOfOrNull {
                    recyclerView.getChildAdapterPosition(recyclerView.getChildAt(it))
                } ?: return
                if (last >= cards.size - VIDEO_GRID_COLUMNS * 2) loadMore()
            }
        })
        openRecommendationOnFirstLoad = savedInstanceState == null
        binding.douyin.setOnClickListener {
            openRecommendationOnFirstLoad = false
            if (!accountSelected && section == Section.RECOMMEND && cards.isNotEmpty()) adapter.open(0) else selectFeed(Section.RECOMMEND)
        }
        binding.search.setOnClickListener { openRecommendationOnFirstLoad = false; showSearch() }
        binding.live.setOnClickListener { openRecommendationOnFirstLoad = false; selectFeed(Section.LIVE) }
        binding.mine.setOnClickListener {
            if (!accountSelected) selectAccount()
            else if (accountState != AccountState.SIGN_IN) refreshAccount()
        }
        binding.accountRetry.setOnClickListener {
            binding.mine.requestFocus()
            refreshAccount()
        }
        binding.favorites.setOnClickListener { section = Section.FAVORITES; load() }
        binding.later.setOnClickListener { section = Section.LATER; load() }
        binding.history.setOnClickListener { section = Section.HISTORY; load() }
        binding.works.setOnClickListener { section = Section.WORKS; load() }
        binding.liked.setOnClickListener { section = Section.LIKED; load() }
        binding.accountSettings.setOnClickListener {
            android.app.AlertDialog.Builder(this).setTitle("账号设置")
                .setItems(arrayOf("重新登录")) { _, _ -> requireAccountLogin() }
                .setNegativeButton("关闭", null).show()
        }
        binding.more.setOnClickListener { loadMore() }
        binding.refresh.setOnClickListener {
            openRecommendationOnFirstLoad = false
            if (accountSelected) refreshAccount() else load()
        }
        binding.douyin.requestFocus()
        load()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openRecommendationOnFirstLoad = false
        when (intent.getStringExtra("open_tab")) {
            "live" -> selectFeed(Section.LIVE)
            "search" -> showSearch()
            "mine" -> { selectAccount(); binding.mine.requestFocus() }
            "recommend" -> selectFeed(Section.RECOMMEND)
        }
        intent.removeExtra("open_tab")
    }
    override fun onResume() {
        super.onResume()
        if (binding.accountLogin.root.isVisible) accountLoginPanel.resume()
    }
    override fun onStop() {
        accountLoginPanel.pause()
        super.onStop()
    }
    override fun onDestroy() {
        accountLoginPanel.stop()
        super.onDestroy()
    }
    private enum class Section { RECOMMEND, SEARCH, LIVE, FAVORITES, LATER, HISTORY, WORKS, LIKED }
    private var section = Section.RECOMMEND
    private var keyword = ""
    private var cursor = 0L
    private var hasMore = false
    private var searchId = ""
    private var searchBacktrace = ""
    private var recommendationPage = 1
    private var accountUid = ""
    private enum class AccountState { CHECKING, SIGN_IN, PROFILE, RETRY }
    private var accountState = AccountState.CHECKING
    private var accountSection = Section.HISTORY
    private val showAccountTabs get() = accountSelected && accountState == AccountState.PROFILE
    private fun showActiveGrid() {
        val requiresLogin = accountSelected && accountState == AccountState.SIGN_IN
        binding.accountTabs.isVisible = showAccountTabs
        binding.accountLoading.isVisible = accountSelected && accountState == AccountState.CHECKING
        binding.accountRetry.isVisible = accountSelected && accountState == AccountState.RETRY
        binding.list.visibility = if (!accountSelected || showAccountTabs) View.VISIBLE else View.INVISIBLE
        binding.accountLogin.root.isVisible = requiresLogin
        if (requiresLogin && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            accountLoginPanel.resume()
        } else {
            accountLoginPanel.pause()
        }
    }
    private fun selectAccount() {
        if (accountSelected) return
        openRecommendationOnFirstLoad = false
        accountSelected = true
        binding.douyin.isSelected = false
        binding.live.isSelected = false
        binding.search.isSelected = false
        binding.mine.isSelected = true
        binding.more.isVisible = false
        refreshAccount()
    }
    private fun selectFeed(target: Section) {
        profileJob?.cancel()
        accountSelected = false
        section = target
        load()
    }
    private fun showSearch() {
        val input = android.widget.EditText(this).apply { setSingleLine(); hint = "搜索视频"; setText(keyword) }
        android.app.AlertDialog.Builder(this).setTitle("搜索抖音").setView(input)
            .setNegativeButton("取消", null).setPositiveButton("搜索") { _, _ -> keyword = input.text.toString().trim(); if (keyword.isNotEmpty()) selectFeed(Section.SEARCH) }.show()
    }
    private fun refreshAccount() {
        if (profileJob?.isActive == true) return
        loadJob?.cancel()
        hasMore = false
        binding.status.text = ""
        val container = (application as DouyinTvApplication).container
        accountState = AccountState.CHECKING
        showActiveGrid()
        profileJob = lifecycleScope.launch {
            try {
                if (!container.content.hasSession()) {
                    accountState = AccountState.SIGN_IN
                    showActiveGrid()
                    return@launch
                }
                val profile = container.content.selfProfile()
                if (!accountSelected) return@launch
                accountUid = profile.secUid
                binding.accountAvatar.load(profile.avatarUrl) { transformations(coil.transform.CircleCropTransformation()) }
                binding.accountInfo.text = profile.nickname.ifBlank { "抖音用户" }
                binding.accountSignature.text = profile.signature.ifBlank { "记录美好生活" }
                binding.accountFollowing.text = "${profile.followingCount}\n关注"
                binding.accountFollowers.text = "${profile.followerCount}\n粉丝"
                binding.accountLikes.text = "${profile.totalFavorited}\n获赞"
                accountState = AccountState.PROFILE
                section = accountSection
                load()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: DouyinSessionExpiredException) {
                if (accountSelected) requireAccountLogin()
            } catch (_: Exception) {
                if (accountSelected) {
                    accountState = AccountState.RETRY
                    showActiveGrid()
                }
            }
        }
    }

    private fun requireAccountLogin() {
        binding.mine.requestFocus()
        val container = (application as DouyinTvApplication).container
        container.sessionStore.clearDouyinLogin()
        loadJob?.cancel()
        hasMore = false
        cards = emptyList()
        accountAdapter.submit(cards)
        accountUid = ""
        accountSection = Section.HISTORY
        accountState = AccountState.SIGN_IN
        binding.status.text = ""
        showActiveGrid()
    }
    private fun load() {
        loadJob?.cancel()
        loadJob = null
        binding.douyin.isSelected = section == Section.RECOMMEND
        binding.live.isSelected = section == Section.LIVE
        binding.search.isSelected = section == Section.SEARCH
        binding.mine.isSelected = section in setOf(Section.FAVORITES, Section.LATER, Section.HISTORY, Section.WORKS, Section.LIKED)
        cursor = 0; searchId = ""; searchBacktrace = ""; recommendationPage = 1; hasMore = false
        if (showAccountTabs) accountSection = section
        showActiveGrid()
        binding.works.isSelected = section == Section.WORKS
        binding.favorites.isSelected = section == Section.FAVORITES
        binding.history.isSelected = section == Section.HISTORY
        binding.later.isSelected = section == Section.LATER
        binding.liked.isSelected = section == Section.LIKED
        binding.list.adapter = if (showAccountTabs) accountAdapter else adapter
        cards = emptyList(); adapter.submit(cards); accountAdapter.submit(cards); binding.more.visibility = android.view.View.GONE
        loadMore()
    }
    private fun loadMore() {
        if (loadJob?.isActive == true) return
        val requested = section
        binding.status.text = "正在加载…"
        loadJob = lifecycleScope.launch {
            try {
                val api = (application as DouyinTvApplication).container.content
                val next = when (requested) {
                    Section.RECOMMEND -> api.recommendations(recommendationPage).also { recommendationPage++; hasMore = it.isNotEmpty() }.mapNotNull(::cardForVideo)
                    Section.LIVE -> api.liveRoomsPage(cursor).let { page ->
                        val advanced = page.nextOffset > cursor
                        cursor = page.nextOffset
                        hasMore = page.hasMore && advanced
                        page.rooms.map { CardItem(it.id, it.title, it.ownerName, it.coverUrl, "", liveRoom = it, live = true) }
                    }
                    Section.SEARCH -> api.search(keyword, cursor, searchId, searchBacktrace).let {
                        if (it.verificationRequired) throw IllegalStateException("搜索需要平台安全验证")
                        cursor = it.cursor; hasMore = it.hasMore; searchId = it.searchId; searchBacktrace = it.backtrace; it.videos.mapNotNull(::cardForVideo)
                    }
                    else -> {
                        if (!api.hasSession()) throw IllegalStateException("请先登录")
                        val page = when (requested) {
                            Section.FAVORITES -> api.favorites(cursor)
                            Section.LATER -> api.watchLater(cursor)
                            Section.HISTORY -> api.history(cursor)
                            Section.WORKS -> { if (accountUid.isBlank()) accountUid = api.selfProfile().secUid; api.authorVideos(accountUid, cursor) }
                            Section.LIKED -> { if (accountUid.isBlank()) accountUid = api.selfProfile().secUid; api.authorLikedVideos(accountUid, cursor) }
                            else -> error("页面不可用")
                        }
                        cursor = page.cursor; hasMore = page.hasMore; page.videos.mapNotNull(::cardForVideo)
                    }
                }
                if (requested != section) return@launch
                cards = (cards + next).distinctBy { it.id }
                adapter.submit(cards)
                accountAdapter.submit(cards)
                binding.more.visibility = if (hasMore) android.view.View.VISIBLE else android.view.View.GONE
                binding.status.text = if (cards.isEmpty()) "暂无内容" else if (showAccountTabs) "已加载 ${cards.size} 条${if (hasMore) " · 还有更多" else ""}" else when (requested) { Section.RECOMMEND -> "推荐"; Section.SEARCH -> "搜索：$keyword"; Section.LIVE -> "直播"; Section.FAVORITES -> "我的收藏"; Section.LATER -> "稍后观看"; Section.HISTORY -> "观看历史"; Section.WORKS -> "我的作品"; Section.LIKED -> "我的喜欢" }
                if (requested == Section.RECOMMEND && openRecommendationOnFirstLoad && cards.isNotEmpty()) { openRecommendationOnFirstLoad = false; adapter.open(0) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { binding.status.text = "加载失败：${e.message ?: "网络或平台暂不可用"}" }
        }
    }
}

internal fun cardForVideo(video: ShortVideo): CardItem? {
    val url = video.playUrls.firstOrNull { it.isNotBlank() } ?: return null
    return CardItem(video.id, video.description, video.authorName, video.coverUrl, url, video = video)
}

internal const val VIDEO_GRID_COLUMNS = 5

internal class VideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<VideoAdapter.Holder>() {
    private var data = emptyList<CardItem>()
    fun submit(items: List<CardItem>) { data = items; notifyDataSetChanged() }
    fun open(position: Int) { if (position in data.indices) onClick(position) }
    class Holder(val binding: ItemVideoCardBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemVideoCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)).also { holder ->
            val tile = holder.binding.tile
            tile.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, view.resources.designPoints(12f).toFloat())
                }
            }
            tile.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
                view.pivotX = (right - left) / 2f
                view.pivotY = (bottom - top).toFloat()
            }
            holder.binding.root.setOnFocusChangeListener { _, focused ->
                tile.animate().cancel()
                tile.animate().scaleX(if (focused) 1.05f else 1f).scaleY(if (focused) 1.05f else 1f)
                    .translationZ(if (focused) tile.resources.designPoints(16f).toFloat() else 0f)
                    .setInterpolator(android.view.animation.PathInterpolator(0.3f, 0.35f, 0.15f, 0.89f))
                    .setDuration(170).start()
            }
        }
    override fun getItemCount() = data.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = data[position]
        holder.binding.title.text = item.title.ifBlank { "视频" }
        val duration = item.video?.durationMs?.takeIf { it > 0 }
        holder.binding.duration.text = duration?.let(::formatVideoDuration).orEmpty()
        holder.binding.duration.visibility = if (duration != null) android.view.View.VISIBLE else android.view.View.GONE
        holder.binding.cover.load(item.cover)
        holder.binding.root.contentDescription = listOfNotNull(item.title.takeIf { it.isNotBlank() }, item.author.takeIf { it.isNotBlank() }, duration?.let(::formatVideoDuration)).joinToString("，")
        holder.binding.root.setOnClickListener { holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(onClick) }
    }
}

internal class AccountVideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<AccountVideoAdapter.Holder>() {
    private var data = emptyList<CardItem>()
    fun submit(items: List<CardItem>) { data = items; notifyDataSetChanged() }
    class Holder(val binding: ItemAccountVideoBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemAccountVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)).also { holder ->
            holder.binding.tile.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 6f * view.resources.displayMetrics.density)
                }
            }
            holder.binding.root.setOnFocusChangeListener { _, focused ->
                holder.binding.tile.animate().cancel()
                holder.binding.tile.animate().scaleX(if (focused) 1.05f else 1f).scaleY(if (focused) 1.05f else 1f)
                    .translationZ(if (focused) 8f * holder.binding.root.resources.displayMetrics.density else 0f).setDuration(170).start()
            }
        }
    override fun getItemCount() = data.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = data[position]
        holder.binding.title.text = item.title.ifBlank { "视频" }
        holder.binding.duration.text = item.video?.durationMs?.takeIf { it > 0 }?.let(::formatVideoDuration).orEmpty()
        holder.binding.duration.visibility = if (item.video?.durationMs?.let { it > 0 } == true) android.view.View.VISIBLE else android.view.View.GONE
        holder.binding.cover.load(item.cover)
        holder.binding.root.setOnClickListener { holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(onClick) }
    }
}

internal fun formatVideoDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%02d:%02d".format(seconds / 60, seconds % 60)
}
