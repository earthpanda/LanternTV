package com.dongpiandi.douyintv

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.dongpiandi.douyintv.databinding.ActivityAuthorBinding
import com.dongpiandi.douyintv.databinding.ItemPlayerRowBinding
import com.dongpiandi.douyintv.model.VideoCollection
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class AuthorActivity : DesignPointsActivity() {
    private lateinit var binding: ActivityAuthorBinding
    private val api get() = (application as DouyinTvApplication).container.content
    private var authorId = ""
    private var mode = "works"
    private var collectionId = ""
    private var cursor = 0L
    private var more = false
    private var job: Job? = null
    private var videos = emptyList<CardItem>()
    private var collections = emptyList<VideoCollection>()
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (::binding.isInitialized) binding.list.onContentGridKey(event)
        return super.dispatchKeyEvent(event)
    }
    private val videoAdapter = VideoAdapter { index ->
        PlaybackQueue.items = videos; PlaybackQueue.index = index; PlaybackQueue.source = Source.DOUYIN
        PlaybackQueue.nextRecommendationPage = null
        PlaybackQueue.nextLiveOffset = null
        startActivity(Intent(this, TvPlayerActivity::class.java))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        authorId = intent.getStringExtra("author_sec_uid").orEmpty()
        if (authorId.isBlank()) { finish(); return }
        binding = ActivityAuthorBinding.inflate(layoutInflater); setContentView(binding.root)
        PageLoadingIndicator(this, binding.status)
        binding.list.configureContentGrid()
        binding.works.setOnClickListener { reset("works") }
        binding.collections.setOnClickListener { reset("collections") }
        binding.more.setOnClickListener { loadPage() }
        binding.works.requestFocus()
        lifecycleScope.launch {
            try { val p = api.authorProfile(authorId); binding.profile.text = "${p.nickname}  ·  粉丝 ${p.followerCount}  ·  获赞 ${p.totalFavorited}\n${p.signature}" }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { binding.profile.text = "作者主页" }
        }
        reset("works")
    }
    private fun reset(next: String) {
        job?.cancel(); mode = next; cursor = 0; more = false; videos = emptyList(); collections = emptyList()
        binding.more.visibility = View.GONE
        binding.list.adapter = if (next == "collections") CollectionAdapter(emptyList()) {} else videoAdapter.also { it.submit(emptyList()) }
        loadPage()
    }
    private fun loadPage() {
        if (job?.isActive == true) return
        val requested = mode; val requestedCursor = cursor
        binding.status.text = "正在加载…"
        job = lifecycleScope.launch {
            try {
                if (requested == "collections") {
                    val page = api.authorCollections(authorId, requestedCursor)
                    if (mode != requested) return@launch
                    cursor = page.cursor; more = page.hasMore; collections = (collections + page.collections).distinctBy { it.id }
                    binding.list.adapter = CollectionAdapter(collections) { selected -> collectionId = selected.id; reset("collection") }
                    binding.status.text = if (collections.isEmpty()) "暂无公开合集" else "合集"
                } else {
                    val page = if (requested == "works") api.authorVideos(authorId, requestedCursor) else api.collectionVideos(collectionId, requestedCursor)
                    if (mode != requested) return@launch
                    cursor = page.cursor; more = page.hasMore; videos = (videos + page.videos.mapNotNull(::cardForVideo)).distinctBy { it.id }
                    videoAdapter.submit(videos); binding.list.adapter = videoAdapter
                    binding.status.text = if (videos.isEmpty()) "暂无视频" else if (requested == "works") "作品" else "合集视频"
                }
                binding.more.visibility = if (more) View.VISIBLE else View.GONE
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { binding.status.text = "加载失败：${e.message ?: "请重试"}" }
        }
    }
}

private class CollectionAdapter(private val data: List<VideoCollection>, private val click: (VideoCollection) -> Unit) : RecyclerView.Adapter<CollectionAdapter.Holder>() {
    class Holder(val binding: ItemPlayerRowBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemPlayerRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun getItemCount() = data.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.binding.root.text = "${data[position].name} · ${data[position].videoCount}条"
        holder.binding.root.setOnClickListener { holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { click(data[it]) } }
    }
}
