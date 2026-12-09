package com.dongpiandi.douyintv

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.dongpiandi.douyintv.databinding.ActivityLanternBinding
import com.dongpiandi.douyintv.databinding.ItemVideoCardBinding
import com.dongpiandi.douyintv.databinding.ItemAccountVideoBinding
import com.example.appupdater.AppUpdater
import kotlinx.coroutines.launch
import com.dongpiandi.douyintv.model.ShortVideo
import com.dongpiandi.douyintv.model.LiveRoom
import com.dongpiandi.douyintv.HomeSection as Section

internal enum class Source(val label: String) { DOUYIN("抖音") }
internal data class CardItem(val id: String, val title: String, val author: String, val cover: String?, val url: String,
    val video: ShortVideo? = null, val liveRoom: LiveRoom? = null, val live: Boolean = false)
internal object PlaybackQueue {
    var items = emptyList<CardItem>()
    var index = 0
    var source = Source.DOUYIN
    var homeFeed: HomeViewModel? = null
}

class LanternActivity : DesignPointsActivity() {
    private lateinit var binding: ActivityLanternBinding
    private lateinit var accountLoginPanel: AccountLoginPanel
    private val homeViewModel by lazy {
        ViewModelProvider(this, viewModelFactory {
            initializer { HomeViewModel((application as DouyinTvApplication).container.content) }
        })[HomeViewModel::class.java]
    }
    private enum class HomePane { FEED, ACCOUNT, SETTINGS }
    private var pane = HomePane.FEED
    private val accountSelected get() = pane == HomePane.ACCOUNT
    private val settingsSelected get() = pane == HomePane.SETTINGS
    private var openingRecommendations = false
    private var returningFromRecommendations = false
    private var pendingShortcutPlayback: Section? = null
    private var pendingAccountWatchFocus: Section? = null
    private var nextAutoLoadMs = 0L
    private val adapter = HomeRowAdapter(::playCard)
    private val liveAdapter = HomeRowAdapter(::playCard)
    private val accountAdapters = mutableMapOf<Section, HomeRowAdapter>()
    private var displayedAccountPage: HomePageState? = null
    private val navigationImagePause by lazy { NavigationImagePause(this) }
    private val listEntryAnchors = mutableMapOf<Section, View>()
    private var lastSearchKeyword = ""
    private val searchEnabled get() = resources.getBoolean(R.bool.lantern_search_enabled)
    private val searchLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringExtra(SearchActivity.EXTRA_KEYWORD)?.let { lastSearchKeyword = it }
    }
    private val contentGrids by lazy { listOf(binding.list, binding.liveList, binding.accountList) }
    private val activeGrid get() = when {
        accountSelected -> binding.accountList
        section == Section.LIVE -> binding.liveList
        else -> binding.list
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::binding.isInitialized) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP) contentGrids.forEach { it.onContentGridKey(event) }
        if (settingsSelected) return super.dispatchKeyEvent(event)
        val grid = activeGrid
        if (event.action != KeyEvent.ACTION_UP) grid.onContentGridKey(event)
        navigationImagePause.onKeyEvent(event, grid)
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            showAccountTabs && binding.mine.hasFocus()
        ) {
            if (event.repeatCount > 0) return true
            if (focusAccountSection() || binding.accountLogout.requestFocus()) return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            event.repeatCount == 0 && showAccountTabs && tabForSection(section).hasFocus() &&
            focusAccountWatch()
        ) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (binding.accountWatch.hasFocus() && focusAccountSection()) return true
            val focused = grid.findFocus()
            if (focused != null && grid.findContainingViewHolder(focused)?.bindingAdapterPosition == 0) {
                // A held Up stops at the first row. A fresh press returns to the list's entry control.
                if (event.repeatCount > 0) return true
                if (returnFocusAboveList()) {
                    grid.cancelContentGridKey()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun returnFocusAboveList(): Boolean {
        if (showAccountTabs) return focusAccountSection() || binding.mine.requestFocus()
        val anchor = listEntryAnchors[section]
        if (anchor != null && anchor.isShown && anchor.requestFocus()) return true
        return tabForSection(section).requestFocus() || (accountSelected && binding.mine.requestFocus())
    }

    private fun focusAccountSection(): Boolean {
        val tab = tabForSection(accountSection)
        return binding.accountSections.isShown && tab.isShown && tab.requestFocus()
    }

    private fun focusAccountWatch(): Boolean {
        if (binding.accountWatch.isShown) return binding.accountWatch.requestFocus()
        if (displayedAccountPage?.cards?.isNotEmpty() == true) return false
        val page = homeViewModel.state.value
        if (page.section != section || !page.loading || page.cards.isNotEmpty()) return false
        pendingAccountWatchFocus = section
        return true
    }

    private fun tabForSection(section: Section): View =
        when (section) {
            Section.RECOMMEND -> binding.douyin
            Section.LIVE -> binding.live
            Section.SEARCH -> binding.search
            Section.WORKS -> binding.works
            Section.LIKED -> binding.liked
            Section.FAVORITES -> binding.favorites
            Section.HISTORY -> binding.history
        }
    private fun playCard(index: Int) {
        if (settingsSelected) return
        if (accountSelected) {
            val displayed = displayedAccountPage ?: return
            if (displayed.cards.getOrNull(index) != null) openPlayer(displayed, index)
            return
        }
        val page = homeViewModel.state.value
        if (page.section != section || page.cards.getOrNull(index) == null) return
        openPlayer(page, index)
    }

    private fun openPlayer(page: HomePageState, index: Int) {
        PlaybackQueue.items = page.cards
        PlaybackQueue.index = index
        PlaybackQueue.homeFeed = homeViewModel.takeIf { page.section.continuesInPlayer }
        startActivity(Intent(this, TvPlayerActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        homeViewModel.prefetchLive()
        lastSearchKeyword = savedInstanceState?.getString(SearchActivity.EXTRA_KEYWORD).orEmpty()
        binding = ActivityLanternBinding.inflate(layoutInflater)
        binding.search.isVisible = searchEnabled
        binding.settingsContent.currentVersion.text = BuildConfig.VERSION_NAME
        binding.settingsContent.checkUpdate.setOnClickListener {
            AppUpdater.checkAndPrompt(this, lifecycleScope, AppUpdateSettings.REPOSITORY)
        }
        setContentView(binding.root)
        accountLoginPanel = AccountLoginPanel(
            binding.accountLogin,
            lifecycleScope,
            (application as DouyinTvApplication).container.qrLogin,
            onSignedIn = {
                binding.mine.requestFocus()
                refreshAccount()
                if (searchEnabled) {
                    lifecycleScope.launch {
                        (application as DouyinTvApplication).container.api.prepareSearchInBackground()
                    }
                }
            },
            onActionHidden = { binding.mine.requestFocus() },
        )
        binding.root.post { if (!isFinishing && !isDestroyed) PlaybackBootstrap.prepare(applicationContext, lifecycleScope) }
        contentGrids.forEach { it.configureContentGrid(rows = true) }
        binding.list.adapter = adapter
        binding.liveList.adapter = liveAdapter
        val entryControls = setOf(binding.live, binding.douyin, binding.mine, binding.search,
            binding.works, binding.liked, binding.favorites, binding.history, binding.accountLogout)
        binding.root.viewTreeObserver.addOnGlobalFocusChangeListener { oldFocus, newFocus ->
            if (oldFocus != null && oldFocus in entryControls && newFocus != null &&
                activeGrid.findFocus() === newFocus) {
                listEntryAnchors[section] = oldFocus
            }
        }
        binding.list.requestCardPrewarm()
        val paginationListener = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (recyclerView === activeGrid && newState == RecyclerView.SCROLL_STATE_IDLE) {
                    navigationImagePause.resumeWhenIdle(recyclerView)
                }
            }
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (recyclerView !== activeGrid || dy <= 0) return
                val last = (0 until recyclerView.childCount).maxOfOrNull {
                    recyclerView.getChildAdapterPosition(recyclerView.getChildAt(it))
                } ?: return
                requestMoreFromList(last)
            }
        }
        contentGrids.forEach { it.addOnScrollListener(paginationListener) }
        binding.douyin.setOnClickListener { selectFeed(Section.RECOMMEND) }
        binding.search.setOnClickListener { showSearch() }
        binding.settings.setOnClickListener { selectSettings() }
        binding.live.setOnClickListener { selectFeed(Section.LIVE) }
        binding.mine.setOnClickListener {
            if (!accountSelected) selectAccount()
            else if (accountState != AccountState.SIGN_IN) refreshAccount()
        }
        binding.accountRetry.setOnClickListener {
            binding.mine.requestFocus()
            refreshAccount()
        }
        binding.accountWatch.setOnClickListener {
            if (binding.accountWatch.hasFocus()) binding.mine.requestFocus()
            openingRecommendations = true
            binding.accountWatch.isVisible = false
            binding.status.text = "正在加载…"
            homeViewModel.show(Section.RECOMMEND)
            homeViewModel.retryEmptyFeed()
            renderPage(homeViewModel.state.value)
        }
        Section.accountSections.forEach { target ->
            val tab = tabForSection(target)
            tab.nextFocusUpId = binding.mine.id
            tab.setOnClickListener {
                selectAccountSection(target)
                if (showAccountTabs && section == target && !focusAccountWatch()) {
                    homeViewModel.show(target, accountUid = accountUid)
                }
            }
            tab.setOnFocusChangeListener { _, focused ->
                if (focused) selectAccountSection(target)
            }
        }
        binding.accountLogout.setOnClickListener {
            pendingShortcutPlayback = null
            requireAccountLogin()
        }
        binding.douyin.requestFocus()
        binding.live.setOnFocusChangeListener { _, focused -> if (focused) selectFeed(Section.LIVE) }
        binding.douyin.setOnFocusChangeListener { _, focused -> if (focused) selectFeed(Section.RECOMMEND) }
        binding.mine.setOnFocusChangeListener { _, focused -> if (focused && !accountSelected) selectAccount() }
        binding.settings.setOnFocusChangeListener { _, focused -> if (focused) selectSettings() }
        if (savedInstanceState?.getBoolean(STATE_SETTINGS_SELECTED) == true) {
            selectSettings()
            binding.settings.requestFocus()
        } else {
            load()
        }
        val restoredShortcut = savedInstanceState?.getString(HomeShortcut.ACTION_EXTRA)
        handleNavigation(intent, restoredShortcut)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { homeViewModel.state.collect(::renderPage) }
                launch { homeViewModel.profile.collect(::renderAccountProfile) }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SearchActivity.EXTRA_KEYWORD, lastSearchKeyword)
        outState.putBoolean(STATE_SETTINGS_SELECTED, settingsSelected)
        val shortcut = HomeShortcut.entries.firstOrNull { it.section == pendingShortcutPlayback }
        outState.putString(HomeShortcut.ACTION_EXTRA, shortcut?.actionId)
        super.onSaveInstanceState(outState)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavigation(intent)
    }

    private fun handleNavigation(intent: Intent, restoredShortcut: String? = null) {
        val actionId = restoredShortcut ?: intent.takeIf { it.action == Intent.ACTION_VIEW }
            ?.getStringExtra(HomeShortcut.ACTION_EXTRA)
        intent.removeExtra(HomeShortcut.ACTION_EXTRA)
        if (actionId != null && '/' in actionId) {
            val item = (application as DouyinTvApplication).container.homeContent.playback(actionId)
            if (item != null) {
                PlaybackQueue.items = listOf(item)
                PlaybackQueue.index = 0
                PlaybackQueue.homeFeed = null
                startActivity(Intent(this, TvPlayerActivity::class.java))
                return
            }
            selectFeed(if (actionId.substringAfter('/').startsWith("room-")) Section.LIVE else Section.RECOMMEND)
            return
        }
        when (val target = HomeShortcut.entries.firstOrNull { it.actionId == actionId }?.section) {
            Section.RECOMMEND, Section.LIVE -> {
                selectFeed(target)
                tabForSection(target).requestFocus()
                pendingShortcutPlayback = target
                renderPage(homeViewModel.state.value)
                return
            }
            Section.HISTORY -> {
                accountSection = Section.HISTORY
                pendingShortcutPlayback = Section.HISTORY
                if (accountSelected) {
                    homeViewModel.clearProfile()
                    refreshAccount()
                } else {
                    selectAccount()
                }
                binding.mine.requestFocus()
                return
            }
            else -> Unit
        }
        when (intent.getStringExtra("open_tab")) {
            "live" -> { selectFeed(Section.LIVE); binding.live.requestFocus() }
            "search" -> showSearch()
            "mine" -> { selectAccount(); binding.mine.requestFocus() }
            "recommend" -> { selectFeed(Section.RECOMMEND); binding.douyin.requestFocus() }
        }
        intent.removeExtra("open_tab")
    }
    override fun onResume() {
        super.onResume()
        if (returningFromRecommendations) {
            returningFromRecommendations = false
            if (showAccountTabs) load()
        }
        if (binding.accountLogin.root.isVisible) accountLoginPanel.resume()
        if (!settingsSelected) activeGrid.requestContentCovers()
    }
    override fun onPause() {
        navigationImagePause.release()
        if (::binding.isInitialized) {
            contentGrids.forEach { it.cancelContentGridKey() }
        }
        super.onPause()
    }
    override fun onStop() {
        accountLoginPanel.pause()
        super.onStop()
    }
    override fun onDestroy() {
        accountLoginPanel.stop()
        super.onDestroy()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::binding.isInitialized) return
        if (hasFocus) {
            if (!settingsSelected) activeGrid.requestContentCovers()
        } else {
            navigationImagePause.release()
            contentGrids.forEach { it.cancelContentGridKey() }
        }
    }
    private var section = Section.RECOMMEND
    private var accountUid = ""
    private enum class AccountState { CHECKING, SIGN_IN, PROFILE, RETRY }
    private var accountState = AccountState.CHECKING
    private var accountSection = Section.HISTORY
    private val showAccountTabs get() = accountSelected && accountState == AccountState.PROFILE
    private fun showActiveGrid() {
        val requiresLogin = accountSelected && accountState == AccountState.SIGN_IN
        val showList = pane == HomePane.FEED || showAccountTabs
        val live = pane == HomePane.FEED && section == Section.LIVE
        binding.live.isSelected = live
        binding.douyin.isSelected = pane == HomePane.FEED && section == Section.RECOMMEND
        binding.mine.isSelected = accountSelected
        binding.settings.isSelected = settingsSelected
        binding.settingsContent.root.isVisible = settingsSelected
        binding.accountTabs.isVisible = showAccountTabs
        binding.homeLoading.isVisible = accountSelected && accountState == AccountState.CHECKING
        binding.accountRetry.isVisible = accountSelected && accountState == AccountState.RETRY
        binding.accountEmpty.isVisible = false
        binding.list.visibility = if (pane == HomePane.FEED && !live) View.VISIBLE else View.INVISIBLE
        binding.liveList.visibility = if (live) View.VISIBLE else View.INVISIBLE
        binding.accountList.visibility = if (showAccountTabs) View.VISIBLE else View.INVISIBLE
        if (binding.accountLogin.root.isVisible != requiresLogin) {
            binding.accountLogin.root.isVisible = requiresLogin
            if (!requiresLogin) accountLoginPanel.pause()
        }
        if (requiresLogin) {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) accountLoginPanel.resume()
        } else if (showList) {
            activeGrid.requestCardPrewarm()
            activeGrid.requestContentCovers()
        }
    }

    private fun selectFeed(target: Section) {
        pendingShortcutPlayback = null
        homeViewModel.clearProfile()
        val changed = section != target || pane != HomePane.FEED
        pane = HomePane.FEED
        if (changed) {
            section = target
            load()
        } else {
            homeViewModel.retryEmptyFeed()
        }
    }

    private fun selectAccount() {
        if (accountSelected) return
        if (pendingShortcutPlayback != Section.HISTORY) pendingShortcutPlayback = null
        homeViewModel.clearProfile()
        homeViewModel.pauseList()
        pane = HomePane.ACCOUNT
        if (accountState == AccountState.PROFILE && homeViewModel.canShowCachedAccount(accountUid)) {
            section = accountSection
        } else {
            accountState = AccountState.CHECKING
        }
        showActiveGrid()
        refreshAccount()
    }

    private fun selectSettings() {
        if (settingsSelected) return
        pane = HomePane.SETTINGS
        pendingShortcutPlayback = null
        pendingAccountWatchFocus = null
        openingRecommendations = false
        homeViewModel.clearProfile()
        homeViewModel.pauseList()
        binding.status.text = ""
        binding.accountWatch.isVisible = false
        showActiveGrid()
    }

    private fun selectAccountSection(target: Section) {
        if (!showAccountTabs || section == target) return
        pendingShortcutPlayback = null
        section = target
        load()
    }

    private fun showSearch() {
        if (!searchEnabled) return
        pendingShortcutPlayback = null
        searchLauncher.launch(Intent(this, SearchActivity::class.java)
            .putExtra(SearchActivity.EXTRA_KEYWORD, lastSearchKeyword))
    }
    private fun refreshAccount() {
        if (homeViewModel.profile.value == HomeProfileState.Loading) return
        openingRecommendations = false
        homeViewModel.refreshProfile()
    }

    private fun renderAccountProfile(result: HomeProfileState) {
        if (!accountSelected) return
        when (result) {
            HomeProfileState.Idle -> return
            HomeProfileState.Loading -> {
                if (showAccountTabs) return
                accountState = AccountState.CHECKING
            }
            HomeProfileState.SignIn -> {
                clearAccountContent()
                accountState = AccountState.SIGN_IN
            }
            HomeProfileState.Failed -> {
                if (showAccountTabs) {
                    Toast.makeText(this, R.string.account_profile_retry, Toast.LENGTH_SHORT).show()
                    return
                }
                accountState = AccountState.RETRY
            }
            HomeProfileState.SessionExpired -> {
                requireAccountLogin()
                return
            }
            is HomeProfileState.Ready -> {
                val profile = result.profile
                CardImageLoader.loadAvatar(binding.accountAvatar, profile.avatarUrl)
                binding.accountInfo.text = profile.nickname.ifBlank { getString(R.string.account_default_name) }
                val signature = profile.signature.trim()
                binding.accountSignature.text = signature
                binding.accountSignature.isVisible = signature.isNotEmpty()
                if (accountUid != profile.secUid) {
                    clearAccountContent()
                    accountUid = profile.secUid
                }
                accountState = AccountState.PROFILE
                section = accountSection
                load()
                return
            }
        }
        showActiveGrid()
    }

    private fun requireAccountLogin() {
        openingRecommendations = false
        binding.accountWatch.isVisible = false
        binding.mine.requestFocus()
        val container = (application as DouyinTvApplication).container
        accountLoginPanel.stop()
        container.qrLogin.signOut()
        homeViewModel.clearAccount()
        clearAccountContent()
        accountSection = Section.HISTORY
        accountState = AccountState.SIGN_IN
        binding.status.text = ""
        showActiveGrid()
    }

    private fun clearAccountContent() {
        displayedAccountPage = null
        accountAdapters.clear()
        binding.accountList.adapter = null
        accountUid = ""
    }

    private fun attachAccountAdapter(target: Section) {
        val selected = accountAdapters.getOrPut(target) { HomeRowAdapter(::playCard) }
        if (binding.accountList.adapter !== selected) {
            binding.accountList.adapter = selected
            binding.accountList.setSelectedPosition(0)
        }
    }

    private fun load() {
        pendingAccountWatchFocus = null
        openingRecommendations = false
        binding.accountWatch.isVisible = false
        nextAutoLoadMs = 0
        if (showAccountTabs) accountSection = section
        binding.works.isSelected = section == Section.WORKS
        binding.favorites.isSelected = section == Section.FAVORITES
        binding.history.isSelected = section == Section.HISTORY
        binding.liked.isSelected = section == Section.LIKED
        showActiveGrid()
        homeViewModel.show(section, accountUid = accountUid)
        renderPage(homeViewModel.state.value)
    }

    private fun requestMoreFromList(lastRow: Int) {
        if (settingsSelected) return
        val page = homeViewModel.state.value
        if (page.section != section || !page.hasMore || page.cards.isEmpty() || lastRow < 0) return
        if (showAccountTabs && displayedAccountPage?.section != page.section) return
        val lastCard = ((lastRow + 1) * VIDEO_GRID_COLUMNS - 1).coerceAtMost(page.cards.lastIndex)
        if (lastCard < page.cards.size - VIDEO_GRID_COLUMNS * 2) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextAutoLoadMs) return
        nextAutoLoadMs = now + 1500
        homeViewModel.requestMore(lastCard)
    }

    private fun renderPage(page: HomePageState) {
        if (settingsSelected) return
        if (openingRecommendations && page.section == Section.RECOMMEND) {
            if (page.cards.isNotEmpty()) {
                openingRecommendations = false
                returningFromRecommendations = true
                binding.status.text = ""
                openPlayer(page, 0)
            } else if (!page.loading) {
                load()
                if (!page.requestTimedOut) {
                    android.widget.Toast.makeText(this, R.string.account_recommendations_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            binding.homeLoading.isVisible = openingRecommendations && page.loading
            return
        }
        if (page.section != section || (accountSelected && !showAccountTabs)) return
        val keepAccountCards = showAccountTabs && page.cards.isEmpty() &&
            (page.loading || page.error != null) && displayedAccountPage?.cards?.isNotEmpty() == true
        binding.homeLoading.isVisible = page.loading && page.cards.isEmpty() && !keepAccountCards
        if (page.loginExpired && accountSelected) {
            requireAccountLogin()
            return
        }
        if (pendingShortcutPlayback == page.section) {
            if (page.cards.isNotEmpty()) {
                pendingShortcutPlayback = null
                openPlayer(page, 0)
            } else if (!page.loading) {
                pendingShortcutPlayback = null
                val message = when {
                    page.section == Section.RECOMMEND -> R.string.account_recommendations_unavailable
                    page.section == Section.LIVE -> R.string.home_shortcut_live_unavailable
                    page.error != null -> R.string.home_shortcut_history_unavailable
                    else -> R.string.home_shortcut_history_empty
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
        when {
            keepAccountCards -> Unit
            showAccountTabs -> {
                displayedAccountPage = page
                attachAccountAdapter(page.section)
                accountAdapters.getValue(page.section).submit(page.cards)
            }
            section == Section.LIVE -> liveAdapter.submit(page.cards)
            else -> adapter.submit(page.cards)
        }
        binding.accountWatch.isVisible = showAccountTabs && !page.loading &&
            page.cards.isEmpty() && page.error == null
        if (pendingAccountWatchFocus == page.section && !page.loading) {
            pendingAccountWatchFocus = null
            if (binding.accountWatch.isShown && tabForSection(page.section).hasFocus()) {
                binding.accountWatch.requestFocus()
            }
        }
        if (showAccountTabs && page.section == Section.LIKED && !keepAccountCards) {
            val message = page.error?.takeIf { !page.loading && page.cards.isEmpty() }
                ?.let { getString(R.string.account_liked_load_failed, it) }
            binding.accountEmpty.text = message
            binding.accountEmpty.isVisible = message != null
        }
        val status = when {
            page.requestTimedOut -> page.error.orEmpty()
            page.error != null -> "加载失败：${page.error}"
            page.cards.isEmpty() && page.loading -> "正在加载…"
            page.cards.isEmpty() -> "暂无内容，请重试"
            showAccountTabs -> "已加载 ${page.cards.size} 条${if (page.hasMore) " · 还有更多" else ""}"
            page.noNewCards && !page.loading && section.continuesInPlayer -> "暂时没有新内容，可重试"
            section == Section.LIVE -> "直播"
            else -> "推荐"
        }
        if (binding.status.text != status) {
            binding.status.text = status
            if (status.startsWith("加载失败")) Toast.makeText(this, status, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val STATE_SETTINGS_SELECTED = "settings_selected"
    }
}

internal fun cardForVideo(video: ShortVideo): CardItem? {
    val url = video.playUrls.firstOrNull { it.isNotBlank() } ?: return null
    return CardItem(video.id, video.description, video.authorName, video.coverUrl, url, video = video)
}

internal const val VIDEO_GRID_COLUMNS = 5

private val CARD_DIFF = object : DiffUtil.ItemCallback<CardItem>() {
    override fun areItemsTheSame(oldItem: CardItem, newItem: CardItem) =
        oldItem.id == newItem.id && (oldItem.liveRoom != null) == (newItem.liveRoom != null)
    override fun areContentsTheSame(oldItem: CardItem, newItem: CardItem) = oldItem == newItem
}

internal class VideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<VideoAdapter.Holder>() {
    private val differ = AsyncListDiffer(this, CARD_DIFF)
    private var latest = emptyList<CardItem>()
    fun submit(items: List<CardItem>) {
        if (latest == items) return
        latest = items.toList()
        differ.submitList(latest)
    }
    class Holder(val binding: ItemVideoCardBinding) : RecyclerView.ViewHolder(binding.root), CardCoverHolder {
        val cover = CardCoverState(binding.cover)
        override fun loadPendingCover() = cover.load()
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemVideoCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)).also { holder ->
            configureCardFocus(holder.binding.root, holder.binding.tile)
        }
    override fun getItemCount() = differ.currentList.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = differ.currentList[position]
        holder.binding.title.text = item.title.ifBlank { "视频" }
        val duration = item.video?.durationMs?.takeIf { it > 0 }
        holder.binding.tile.setDuration(duration)
        holder.cover.prepare(item.cover)
        scheduleAttachedCover(holder)
        applyCardFocus(holder.binding.tile, holder.binding.root.hasFocus(), animate = false)
        holder.binding.root.contentDescription = listOfNotNull(item.title.takeIf { it.isNotBlank() }, item.author.takeIf { it.isNotBlank() }, duration?.let(::formatVideoDuration)).joinToString("，")
        holder.binding.root.setOnClickListener {
            val index = holder.bindingAdapterPosition
            val shown = differ.currentList.getOrNull(index)
            val current = latest.getOrNull(index)
            if (index != RecyclerView.NO_POSITION && shown != null && current != null && CARD_DIFF.areItemsTheSame(shown, current)) onClick(index)
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.cover.clear()
        applyCardFocus(holder.binding.tile, focused = false, animate = false)
        super.onViewRecycled(holder)
    }
    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.binding.tile.animate().cancel()
        return !holder.binding.root.hasTransientState()
    }
}

internal class AccountVideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<AccountVideoAdapter.Holder>() {
    private val differ = AsyncListDiffer(this, CARD_DIFF)
    private var latest = emptyList<CardItem>()
    fun submit(items: List<CardItem>) {
        if (latest == items) return
        latest = items.toList()
        differ.submitList(latest)
    }
    class Holder(val binding: ItemAccountVideoBinding) : RecyclerView.ViewHolder(binding.root), CardCoverHolder {
        val cover = CardCoverState(binding.cover)
        override fun loadPendingCover() = cover.load()
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemAccountVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)).also { holder ->
            configureCardFocus(holder.binding.root, holder.binding.tile)
        }
    override fun getItemCount() = differ.currentList.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = differ.currentList[position]
        holder.binding.title.text = item.title.ifBlank { "视频" }
        holder.binding.tile.setDuration(item.video?.durationMs)
        holder.cover.prepare(item.cover)
        scheduleAttachedCover(holder)
        applyCardFocus(holder.binding.tile, holder.binding.root.hasFocus(), animate = false)
        holder.binding.root.setOnClickListener {
            val index = holder.bindingAdapterPosition
            val shown = differ.currentList.getOrNull(index)
            val current = latest.getOrNull(index)
            if (index != RecyclerView.NO_POSITION && shown != null && current != null && CARD_DIFF.areItemsTheSame(shown, current)) onClick(index)
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.cover.clear()
        applyCardFocus(holder.binding.tile, focused = false, animate = false)
        super.onViewRecycled(holder)
    }
    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.binding.tile.animate().cancel()
        return !holder.binding.root.hasTransientState()
    }
}

private val cardFocusInterpolator = android.view.animation.PathInterpolator(0.3f, 0.35f, 0.15f, 0.89f)

internal fun configureCardFocus(
    root: View,
    tile: View,
    showFocus: (Boolean, Boolean) -> Unit = { focused, animate -> applyCardFocus(tile, focused, animate) },
) {
    tile.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
        view.pivotX = (right - left) / 2f
        view.pivotY = (bottom - top).toFloat()
    }
    root.setOnFocusChangeListener { view, focused ->
        val behavior = view.contentGridScrollBehavior()
        if (behavior?.suppressFocusVisuals != true) {
            showFocus(focused, behavior?.isSinglePress != false)
        }
    }
}

internal fun applyCardFocus(tile: android.view.View, focused: Boolean, animate: Boolean) {
    val scale = if (focused) 1.05f else 1f
    val lift = if (focused) tile.resources.designPoints(16f).toFloat() else 0f
    tile.animate().cancel()
    if (animate) {
        tile.animate().scaleX(scale).scaleY(scale).translationZ(lift)
            .setInterpolator(cardFocusInterpolator)
            .setDuration(170).start()
    } else {
        tile.scaleX = scale
        tile.scaleY = scale
        tile.translationZ = lift
    }
}

internal fun formatVideoDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%02d:%02d".format(seconds / 60, seconds % 60)
}
