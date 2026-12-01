package com.manh.marvelreader

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.manh.marvelreader.databinding.ActivityComicDetailBinding
import com.manh.marvelreader.model.ComicChapter
import com.manh.marvelreader.scraper.ComicScraper
import com.manh.marvelreader.storage.ComicStorage
import kotlinx.coroutines.launch

class ComicDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityComicDetailBinding
    private lateinit var storage: ComicStorage
    private val chapters = mutableListOf<ComicChapter>()
    private lateinit var adapter: ChapterAdapter
    private var isDownloading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityComicDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = ComicStorage(this)

        val title = intent.getStringExtra("TITLE") ?: "Chi tiết bộ truyện"
        val url = intent.getStringExtra("URL") ?: ""

        binding.tvDetailTitle.text = title
        binding.btnBackDetail.setOnClickListener { finish() }

        adapter = ChapterAdapter(
            items = chapters,
            onRead = { chapter ->
                val intent = Intent(this, ReaderActivity::class.java).apply {
                    putExtra("TITLE", chapter.title)
                    putExtra("CHAPTER_ID", chapter.url.hashCode().toString())
                    putExtra("CHAPTER_URL", chapter.url)
                }
                startActivity(intent)
            },
            onDownload = { chapter ->
                if (!isDownloading) {
                    downloadChapterOffline(chapter)
                } else {
                    Toast.makeText(this, "Đang tải một tập khác, vui lòng đợi...", Toast.LENGTH_SHORT).show()
                }
            }
        )

        binding.rvChapters.layoutManager = LinearLayoutManager(this)
        binding.rvChapters.adapter = adapter

        if (url.isNotBlank()) {
            loadChapters(url)
        }
    }

    private fun loadChapters(url: String) {
        binding.progressDetail.visibility = View.VISIBLE
        binding.tvChapterCount.text = "Đang lấy danh sách tập..."
        lifecycleScope.launch {
            try {
                val list = ComicScraper.fetchChapters(url)
                chapters.clear()
                chapters.addAll(list)
                adapter.notifyDataSetChanged()
                binding.tvChapterCount.text = "Tổng số tập tìm thấy: ${list.size}"
            } catch (e: Exception) {
                binding.tvChapterCount.text = "Lỗi tải danh sách tập: ${e.localizedMessage}"
            } finally {
                binding.progressDetail.visibility = View.GONE
            }
        }
    }

    private fun downloadChapterOffline(chapter: ComicChapter) {
        isDownloading = true
        binding.layoutDownloadBar.visibility = View.VISIBLE
        binding.tvDownloadStatus.text = "Đang lấy danh sách trang ảnh của '${chapter.title}'..."
        binding.pbDownload.progress = 0

        lifecycleScope.launch {
            try {
                val urls = ComicScraper.fetchChapterImages(chapter.url)
                if (urls.isEmpty()) {
                    Toast.makeText(this@ComicDetailActivity, "Không tìm thấy ảnh truyện trong tập này!", Toast.LENGTH_LONG).show()
                    return@launch
                }

                val saved = storage.downloadChapter(chapter.title, urls) { done, total ->
                    binding.tvDownloadStatus.text = "Đang tải '${chapter.title}': $done / $total trang"
                    binding.pbDownload.progress = (done * 100) / total.coerceAtLeast(1)
                }

                Toast.makeText(
                    this@ComicDetailActivity,
                    "Đã tải xong '${saved.title}' (${saved.pageCount} trang) vào Thư viện Offline!",
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Toast.makeText(this@ComicDetailActivity, "Lỗi tải tập: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            } finally {
                isDownloading = false
                binding.layoutDownloadBar.visibility = View.GONE
            }
        }
    }

    private class ChapterAdapter(
        private val items: List<ComicChapter>,
        private val onRead: (ComicChapter) -> Unit,
        private val onDownload: (ComicChapter) -> Unit
    ) : RecyclerView.Adapter<ChapterAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvTitle: TextView = v.findViewById(R.id.tvChapterTitle)
            val btnRead: Button = v.findViewById(R.id.btnReadOnline)
            val btnDownload: Button = v.findViewById(R.id.btnDownloadChapter)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_chapter, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.btnRead.setOnClickListener { onRead(item) }
            holder.btnDownload.setOnClickListener { onDownload(item) }
        }

        override fun getItemCount() = items.size
    }
}
