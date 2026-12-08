package com.manh.marvelreader

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class ReaderActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityReaderBinding
    private lateinit var storage: ComicStorage

    private val pageSources = mutableListOf<PageSource>()
    private lateinit var pageAdapter: PageAdapter
    private var pagerSnapHelper: PagerSnapHelper? = null

    private var isTranslationEnabled = false
    private var isTtsEnabled = false
    private var isAutoScrollEnabled = true
    private var isHorizontalMode = false
    private var chapterId: String = "temp"
    private var currentVisiblePage: Int = 0

    private var textToSpeech: TextToSpeech? = null
    private var isTtsReady = false

    private val handler = Handler(Looper.getMainLooper())
    private var autoAdvanceRunnable: Runnable? = null

    private val originalBitmapCache = LinkedHashMap<Int, Bitmap>()
    private val translatedBitmapCache = LinkedHashMap<Int, Bitmap>()
    private val spokenTextCache = mutableMapOf<Int, List<ComicTranslator.SpokenItem>>()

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
        textToSpeech = TextToSpeech(this, this)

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

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = textToSpeech?.setLanguage(Locale("vi", "VN"))
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                textToSpeech?.setLanguage(Locale.getDefault())
            }
            isTtsReady = true
            setupTtsProgressListener()
        }
    }

    private fun setupTtsProgressListener() {
        textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                utteranceId ?: return
                val parts = utteranceId.split("_")
                if (parts.size >= 4 && parts[0] == "page") {
                    val page = parts[1].toIntOrNull() ?: return
                    val idx = parts[2].toIntOrNull() ?: return
                    runOnUiThread {
                        if (isAutoScrollEnabled) {
                            scrollToSentence(page, idx)
                        }
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                utteranceId ?: return
                val parts = utteranceId.split("_")
                if (parts.size >= 4 && parts[0] == "page") {
                    val page = parts[1].toIntOrNull() ?: return
                    val idx = parts[2].toIntOrNull() ?: return
                    val total = parts[3].toIntOrNull() ?: return
                    if (idx == total - 1) {
                        runOnUiThread {
                            if (isAutoScrollEnabled && (isTtsEnabled || isTranslationEnabled)) {
                                autoAdvanceToNextPage(page)
                            }
                        }
                    }
                }
            }

            override fun onError(utteranceId: String?) {}
        })
    }

    private fun scrollToSentence(page: Int, index: Int) {
        val items = spokenTextCache[page] ?: return
        val item = items.getOrNull(index) ?: return

        if (isHorizontalMode) {
            binding.rvPages.smoothScrollToPosition(page)
            return
        }

        val holder = binding.rvPages.findViewHolderForAdapterPosition(page)
        if (holder != null) {
            val itemView = holder.itemView
            val pageHeight = itemView.height
            val targetYInView = itemView.top + (pageHeight * item.relY).toInt()
            val targetScrollY = targetYInView - (binding.rvPages.height / 3)
            if (abs(targetScrollY) > 20) {
                binding.rvPages.smoothScrollBy(0, targetScrollY)
            }
        } else {
            binding.rvPages.smoothScrollToPosition(page)
        }
    }

    private fun autoAdvanceToNextPage(currentPage: Int) {
        autoAdvanceRunnable?.let { handler.removeCallbacks(it) }
        val nextPage = currentPage + 1
        if (nextPage < pageSources.size) {
            autoAdvanceRunnable = Runnable {
                if (isTtsEnabled && isAutoScrollEnabled) {
                    currentVisiblePage = nextPage
                    binding.rvPages.smoothScrollToPosition(nextPage)
                    binding.tvPageIndicator.text = "${nextPage + 1} / ${pageSources.size}"
                    storage.saveLastReadPage(chapterId, nextPage)

                    handler.postDelayed({
                        if (isTtsEnabled) {
                            speakPage(nextPage)
                        }
                    }, 500)
                }
            }
            handler.postDelayed(autoAdvanceRunnable!!, 800)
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
                if (pos >= 0 && pos != currentVisiblePage && pageSources.isNotEmpty()) {
                    currentVisiblePage = pos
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
                binding.btnToggleTranslate.text = "Dịch: BẬT"
                binding.btnToggleTranslate.backgroundTintList = ColorStateList.valueOf(getColor(R.color.marvel_red))
            } else {
                binding.btnToggleTranslate.text = "Dịch: TẮT"
                binding.btnToggleTranslate.backgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_card))
                stopSpeaking()
            }
            pageAdapter.notifyDataSetChanged()
        }

        binding.btnToggleTts.setOnClickListener {
            if (!isTtsReady) {
                Toast.makeText(this, "Đang khởi động giọng đọc tiếng Việt...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isTtsEnabled = !isTtsEnabled
            if (isTtsEnabled) {
                if (!isTranslationEnabled) {
                    isTranslationEnabled = true
                    binding.btnToggleTranslate.text = "Dịch: BẬT"
                    binding.btnToggleTranslate.backgroundTintList = ColorStateList.valueOf(getColor(R.color.marvel_red))
                    pageAdapter.notifyDataSetChanged()
                }
                binding.btnToggleTts.text = "Loa: BẬT"
                binding.btnToggleTts.backgroundTintList = ColorStateList.valueOf(getColor(R.color.accent_gold))
                speakPage(currentVisiblePage)
            } else {
                binding.btnToggleTts.text = "Loa: TẮT"
                binding.btnToggleTts.backgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_card))
                stopSpeaking()
            }
        }

        binding.btnToggleAutoScroll.setOnClickListener {
            isAutoScrollEnabled = !isAutoScrollEnabled
            if (isAutoScrollEnabled) {
                binding.btnToggleAutoScroll.text = "Cuộn: BẬT"
                binding.btnToggleAutoScroll.backgroundTintList = ColorStateList.valueOf(getColor(R.color.accent_gold))
                Toast.makeText(this, "Đã bật tự động cuộn theo giọng đọc!", Toast.LENGTH_SHORT).show()
            } else {
                binding.btnToggleAutoScroll.text = "Cuộn: TẮT"
                binding.btnToggleAutoScroll.backgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_card))
            }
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

    private fun speakPage(position: Int) {
        stopSpeaking()
        autoAdvanceRunnable?.let { handler.removeCallbacks(it) }

        if (isTranslationEnabled && !translatedBitmapCache.containsKey(position)) {
            return
        }

        val items = spokenTextCache[position]
        if (items.isNullOrEmpty()) {
            if (isTtsEnabled && isAutoScrollEnabled) {
                autoAdvanceRunnable = Runnable {
                    if (isTtsEnabled && isAutoScrollEnabled && position == currentVisiblePage) {
                        autoAdvanceToNextPage(position)
                    }
                }
                handler.postDelayed(autoAdvanceRunnable!!, 3500)
            }
            return
        }

        items.forEachIndexed { idx, item ->
            val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val utteranceId = "page_${position}_${idx}_${items.size}"
            textToSpeech?.speak(item.text, queueMode, null, utteranceId)
        }
    }

    private fun stopSpeaking() {
        autoAdvanceRunnable?.let { handler.removeCallbacks(it) }
        textToSpeech?.stop()
    }

    override fun onDestroy() {
        stopSpeaking()
        textToSpeech?.shutdown()
        super.onDestroy()
    }

    private fun loadOfflinePages(folder: File) {
        val files = storage.getSortedImageFiles(folder)
        pageSources.clear()
        pageSources.addAll(files.map { PageSource.LocalFile(it) })
        pageAdapter.notifyDataSetChanged()

        val savedPage = storage.getLastReadPage(chapterId).coerceIn(0, (pageSources.size - 1).coerceAtLeast(0))
        currentVisiblePage = savedPage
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

                holder.imageView.setImageBitmap(orig)

                if (isTranslationEnabled) {
                    val cachedTrans = translatedBitmapCache[position]
                    if (cachedTrans != null) {
                        holder.imageView.setImageBitmap(cachedTrans)
                        if (isTtsEnabled && position == currentVisiblePage) {
                            speakPage(position)
                        }
                    } else {
                        holder.tvBadge.visibility = View.VISIBLE
                        val result = try {
                            ComicTranslator.translateComicPage(this@ReaderActivity, orig)
                        } catch (e: Exception) {
                            ComicTranslator.ComicPageResult(orig, emptyList())
                        }

                        if (translatedBitmapCache.size > 10) {
                            val oldestKey = translatedBitmapCache.keys.firstOrNull()
                            if (oldestKey != null) translatedBitmapCache.remove(oldestKey)
                        }

                        translatedBitmapCache[position] = result.bitmap
                        spokenTextCache[position] = result.spokenItems
                        holder.imageView.setImageBitmap(result.bitmap)
                        holder.tvBadge.visibility = View.GONE

                        if (isTtsEnabled && position == currentVisiblePage) {
                            speakPage(position)
                        }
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
