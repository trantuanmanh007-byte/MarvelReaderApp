package com.manh.marvelreader

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.manh.marvelreader.databinding.ActivityReaderBinding
import com.manh.marvelreader.scraper.ComicScraper
import com.manh.marvelreader.storage.ComicStorage
import com.manh.marvelreader.translator.ComicTranslator
import com.manh.marvelreader.ui.ZoomImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

class ReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReaderBinding
    private lateinit var storage: ComicStorage

    private val pageSources = mutableListOf<PageSource>()
    private lateinit var pageAdapter: PageAdapter
    private var pagerSnapHelper: PagerSnapHelper? = null

    private var isTranslationEnabled = false
    private var isHorizontalMode = false
    private var chapterId: String = "temp"

    // Bộ nhớ đệm Bitmap trong phiên đọc để lật trang mượt mà
    private val originalBitmapCache = LinkedHashMap<Int, Bitmap>()
    private val translatedBitmapCache = LinkedHashMap<Int, Bitmap>()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    sealed class PageSource {
        data class LocalFile(val file: File) : PageSource()
        data class RemoteUrl(val url: String) : PageSource()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = ComicStorage(this)

        val title = intent.getStringExtra("TITLE") ?: "Đọc truyện"
        chapterId = intent.getStringExtra("CHAPTER_ID") ?: title.hashCode().toString()
        val offlineFolder = intent.getStringExtra("OFFLINE_FOLDER")
        val chapterUrl = intent.getStringExtra("CHAPTER_URL")

        binding.tvReaderTitle.text = title

        setupReaderRecyclerView()
        setupControls()

        if (!offlineFolder.isNullOrBlank()) {
            loadOfflinePages(File(offlineFolder))
        } else if (!chapterUrl.isNullOrBlank()) {
            loadOnlinePages(chapterUrl)
        } else {
            Toast.makeText(this, "Không có dữ liệu trang truyện", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun setupReaderRecyclerView() {
        pageAdapter = PageAdapter()
        binding.rvPages.layoutManager = LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
        binding.rvPages.adapter = pageAdapter

        binding.rvPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val pos = lm.findFirstVisibleItemPosition()
                if (pos >= 0 && pageSources.isNotEmpty()) {
                    binding.tvPageIndicator.text = "${pos + 1} / ${pageSources.size}"
                    storage.saveLastReadPage(chapterId, pos)
                }
            }
        })
    }

    private fun setupControls() {
        binding.btnCloseReader.setOnClickListener { finish() }

        binding.btnToggleTranslate.setOnClickListener {
            isTranslationEnabled = !isTranslationEnabled
            if (isTranslationEnabled) {
                binding.btnToggleTranslate.text = getString(R.string.btn_translate_on)
                binding.btnToggleTranslate.backgroundTintList = ColorStateList.valueOf(getColor(R.color.marvel_red))
                Toast.makeText(this, "Đã bật tự động Việt hóa bóng thoại AI!", Toast.LENGTH_SHORT).show()
            } else {
                binding.btnToggleTranslate.text = getString(R.string.btn_translate_off)
                binding.btnToggleTranslate.backgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_card))
            }
            pageAdapter.notifyDataSetChanged()
        }

        binding.btnToggleMode.setOnClickListener {
            isHorizontalMode = !isHorizontalMode
            val lm = binding.rvPages.layoutManager as? LinearLayoutManager
            val currentPos = lm?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0

            if (isHorizontalMode) {
                binding.btnToggleMode.text = getString(R.string.mode_horizontal)
                binding.rvPages.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
                if (pagerSnapHelper == null) {
                    pagerSnapHelper = PagerSnapHelper()
                }
                pagerSnapHelper?.attachToRecyclerView(binding.rvPages)
            } else {
                binding.btnToggleMode.text = getString(R.string.mode_vertical)
                pagerSnapHelper?.attachToRecyclerView(null)
                binding.rvPages.layoutManager = LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
            }
            pageAdapter.notifyDataSetChanged()
            binding.rvPages.scrollToPosition(currentPos)
        }

        binding.btnToggleBars.setOnClickListener {
            binding.readerTopBar.visibility = View.GONE
            binding.readerBottomBar.visibility = View.GONE
            binding.btnShowBars.visibility = View.VISIBLE
        }

        binding.btnShowBars.setOnClickListener {
            binding.readerTopBar.visibility = View.VISIBLE
            binding.readerBottomBar.visibility = View.VISIBLE
            binding.btnShowBars.visibility = View.GONE
        }
    }

    private fun loadOfflinePages(folder: File) {
        val files = storage.getSortedImageFiles(folder)
        pageSources.clear()
        pageSources.addAll(files.map { PageSource.LocalFile(it) })
        pageAdapter.notifyDataSetChanged()

        val savedPage = storage.getLastReadPage(chapterId).coerceIn(0, (pageSources.size - 1).coerceAtLeast(0))
        binding.tvPageIndicator.text = "${savedPage + 1} / ${pageSources.size}"
        binding.rvPages.scrollToPosition(savedPage)
    }

    private fun loadOnlinePages(chapterUrl: String) {
        binding.progressReader.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val urls = ComicScraper.fetchChapterImages(chapterUrl)
                if (urls.isEmpty()) {
                    Toast.makeText(this@ReaderActivity, "Không tìm thấy trang ảnh nào!", Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }
                pageSources.clear()
                pageSources.addAll(urls.map { PageSource.RemoteUrl(it) })
                pageAdapter.notifyDataSetChanged()
                binding.tvPageIndicator.text = "1 / ${pageSources.size}"
            } catch (e: Exception) {
                Toast.makeText(this@ReaderActivity, "Lỗi tải trang truyện: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                finish()
            } finally {
                binding.progressReader.visibility = View.GONE
            }
        }
    }

    private suspend fun loadSourceBitmap(position: Int, source: PageSource): Bitmap? = withContext(Dispatchers.IO) {
        originalBitmapCache[position]?.let { return@withContext it }

        val bmp = when (source) {
            is PageSource.LocalFile -> BitmapFactory.decodeFile(source.file.absolutePath)
            is PageSource.RemoteUrl -> {
                try {
                    val req = Request.Builder()
                        .url(source.url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36")
                        .header("Referer", "https://readallcomics.com/")
                        .build()
                    httpClient.newCall(req).execute().use { res ->
                        if (res.isSuccessful) {
                            res.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
                        } else null
                    }
                } catch (e: Exception) {
                    null
                }
            }
        }

        if (bmp != null) {
            // Giới hạn bộ nhớ cache tối đa 12 trang gần nhất tránh tràn RAM
            if (originalBitmapCache.size > 12) {
                val oldestKey = originalBitmapCache.keys.firstOrNull()
                if (oldestKey != null) originalBitmapCache.remove(oldestKey)
            }
            originalBitmapCache[position] = bmp
        }
        bmp
    }

    private inner class PageAdapter : RecyclerView.Adapter<PageAdapter.PageVH>() {

        inner class PageVH(v: View) : RecyclerView.ViewHolder(v) {
            val imageView: ZoomImageView = v.findViewById(R.id.ivComicPage)
            val tvBadge: TextView = v.findViewById(R.id.tvTranslatingBadge)
            var loadJob: Job? = null
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_comic_page, parent, false)
            return PageVH(v)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            holder.loadJob?.cancel()
            holder.imageView.resetZoom()
            holder.imageView.setImageBitmap(null)
            holder.tvBadge.visibility = View.GONE

            // Điều chỉnh chiều cao phù hợp chế độ cuộn dọc hoặc lật ngang
            val lp = holder.itemView.layoutParams
            if (isHorizontalMode) {
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                holder.imageView.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
            } else {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                holder.imageView.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            holder.itemView.layoutParams = lp

            val source = pageSources[position]
            holder.loadJob = lifecycleScope.launch {
                val orig = loadSourceBitmap(position, source)
                if (orig == null) return@launch

                // Hiển thị ngay ảnh gốc trước cho mượt
                holder.imageView.setImageBitmap(orig)

                if (isTranslationEnabled) {
                    val cachedTrans = translatedBitmapCache[position]
                    if (cachedTrans != null) {
                        holder.imageView.setImageBitmap(cachedTrans)
                    } else {
                        holder.tvBadge.visibility = View.VISIBLE
                        val translated = try {
                            ComicTranslator.translateComicPage(orig)
                        } catch (e: Exception) {
                            orig
                        }
                        if (translatedBitmapCache.size > 10) {
                            val oldestKey = translatedBitmapCache.keys.firstOrNull()
                            if (oldestKey != null) translatedBitmapCache.remove(oldestKey)
                        }
                        translatedBitmapCache[position] = translated
                        holder.imageView.setImageBitmap(translated)
                        holder.tvBadge.visibility = View.GONE
                    }
                }
            }
        }

        override fun onViewRecycled(holder: PageVH) {
            super.onViewRecycled(holder)
            holder.loadJob?.cancel()
        }

        override fun getItemCount() = pageSources.size
    }
}
