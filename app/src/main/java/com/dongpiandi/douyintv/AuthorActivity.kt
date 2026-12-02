package com.dongpiandi.douyintv

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dongpiandi.douyintv.databinding.ActivityAuthorBinding
import com.dongpiandi.douyintv.databinding.ItemPlayerRowBinding
import com.dongpiandi.douyintv.model.VideoCollection
import kotlinx.coroutines.launch

class AuthorActivity : DesignPointsActivity() {
    private lateinit var binding: ActivityAuthorBinding
    private lateinit var viewModel: AuthorViewModel
    private val collectionAdapter = CollectionAdapter { selected ->
        viewModel.show(AuthorSection.COLLECTION, selected.id)
    }
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (::binding.isInitialized) binding.list.onContentGridKey(event)
        return super.dispatchKeyEvent(event)
    }
    private val videoAdapter = VideoAdapter { index ->
        val videos = viewModel.state.value.videos
        if (videos.getOrNull(index) == null) return@VideoAdapter
        PlaybackQueue.items = videos
        PlaybackQueue.index = index
        PlaybackQueue.source = Source.DOUYIN
        PlaybackQueue.homeFeed = null
        startActivity(Intent(this, TvPlayerActivity::class.java))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val authorId = intent.getStringExtra("author_sec_uid").orEmpty()
        if (authorId.isBlank()) { finish(); return }
        viewModel = ViewModelProvider(this, viewModelFactory {
            initializer { AuthorViewModel((application as DouyinTvApplication).container.content, authorId) }
        })[AuthorViewModel::class.java]
        binding = ActivityAuthorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        PageLoadingIndicator(this, binding.status)
        binding.list.configureContentGrid()
        binding.works.setOnClickListener { viewModel.show(AuthorSection.WORKS) }
        binding.collections.setOnClickListener { viewModel.show(AuthorSection.COLLECTIONS) }
        binding.more.setOnClickListener { viewModel.loadMore() }
        binding.works.requestFocus()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch {
                    viewModel.profile.collect { profile ->
                        binding.profile.text = profile?.let {
                            "${it.nickname}  ·  粉丝 ${it.followerCount}  ·  获赞 ${it.totalFavorited}\n${it.signature}"
                        } ?: "作者主页"
                    }
                }
            }
        }
    }

    private fun render(state: AuthorState) {
        val collections = state.section == AuthorSection.COLLECTIONS
        val adapter = if (collections) collectionAdapter else videoAdapter
        if (binding.list.adapter !== adapter) binding.list.adapter = adapter
        if (collections) collectionAdapter.submitList(state.collections) else videoAdapter.submit(state.videos)

        val empty = if (collections) state.collections.isEmpty() else state.videos.isEmpty()
        binding.more.visibility = if (state.hasMore && !state.loading && (!empty || state.error != null)) View.VISIBLE else View.GONE
        binding.status.text = when {
            state.error != null -> "加载失败：${state.error}"
            state.loading -> "正在加载…"
            collections -> if (empty) "暂无公开合集" else "合集"
            empty -> "暂无视频"
            state.section == AuthorSection.WORKS -> "作品"
            else -> "合集视频"
        }
    }
}

private class CollectionAdapter(private val click: (VideoCollection) -> Unit) :
    ListAdapter<VideoCollection, CollectionAdapter.Holder>(object : DiffUtil.ItemCallback<VideoCollection>() {
        override fun areItemsTheSame(old: VideoCollection, new: VideoCollection) = old.id == new.id
        override fun areContentsTheSame(old: VideoCollection, new: VideoCollection) = old == new
    }) {
    class Holder(val binding: ItemPlayerRowBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemPlayerRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        holder.binding.root.text = "${item.name} · ${item.videoCount}条"
        holder.binding.root.setOnClickListener {
            val currentPosition = holder.bindingAdapterPosition
            if (currentPosition != RecyclerView.NO_POSITION) click(getItem(currentPosition))
        }
    }
}
