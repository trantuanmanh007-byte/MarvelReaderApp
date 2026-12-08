package com.manh.marvelreader

import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.manh.marvelreader.databinding.ActivityMainBinding
import com.manh.marvelreader.model.ComicSeries
import com.manh.marvelreader.model.OfflineChapter
import com.manh.marvelreader.scraper.ComicScraper
import com.manh.marvelreader.storage.ComicStorage
import com.manh.marvelreader.translator.ComicTranslator
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: ComicStorage
    private val searchResults = mutableListOf<ComicSeries>()
    private val offlineList = mutableListOf<OfflineChapter>()

    private lateinit var searchAdapter: SearchAdapter
    private lateinit var libraryAdapter: LibraryAdapter

    private val marvelQuickTags = listOf(
        "Spider-Man", "Avengers", "X-Men", "Iron Man", "Deadpool", "Venom", "Thor", "Wolverine"
    )

    private val cbzPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importCbzFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = ComicStorage(this)

        setupQuickChips()
        setupRecyclerViews()
        setupListeners()
        initTranslationModel()

        // Tự động kiểm tra OTA ngầm khi mở ứng dụng
        lifecycleScope.launch {
            AppUpdater.checkUpdate(this@MainActivity, isManualCheck = false)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshOfflineLibrary()
    }

    private fun initTranslationModel() {
        val prefs = getSharedPreferences("marvel_reader_prefs", MODE_PRIVATE)
        val hasKey = prefs.getString("gemini_api_key", "")?.isNotBlank() == true

        binding.tvModelStatus.text = if (hasKey) "AI Dịch: Gemini Flash (Chuẩn)" else "AI Dịch: Chạm để nhập Key"
        binding.tvModelStatus.setOnClickListener {
            val input = android.widget.EditText(this).apply {
                hint = "Dán Gemini API Key vào đây..."
                setText(prefs.getString("gemini_api_key", ""))
            }
            AlertDialog.Builder(this)
                .setTitle("Cài đặt AI Dịch Chuẩn Xác")
                .setMessage("Nhập Gemini API Key miễn phí từ aistudio.google.com để câu thoại dịch tự nhiên và đúng chất comic:")
                .setView(input)
                .setPositiveButton("Lưu") { _, _ ->
                    val key = input.text.toString().trim()
                    prefs.edit().putString("gemini_api_key", key).apply()
                    binding.tvModelStatus.text = if (key.isNotBlank()) "AI Dịch: Gemini Flash (Chuẩn)" else "AI Dịch: ML Kit Offline"
                    Toast.makeText(this, "Đã lưu API Key thành công!", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Hủy", null)
                .show()
        }

        lifecycleScope.launch {
            ComicTranslator.ensureModelDownloaded()
        }
    }

    private fun setupQuickChips() {
        binding.chipContainer.removeAllViews()
        for (hero in marvelQuickTags) {
            val tv = TextView(this).apply {
                text = hero
                setTextColor(getColor(R.color.text_primary))
                textSize = 12f
                setBackgroundResource(R.drawable.bg_chip)
                setPadding(28, 14, 28, 14)
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                params.marginEnd = 16
                layoutParams = params
                setOnClickListener {
                    binding.etSearch.setText(hero)
                    performSearch(hero)
                }
            }
            binding.chipContainer.addView(tv)
        }
    }

    private fun setupRecyclerViews() {
        searchAdapter = SearchAdapter(searchResults) { series ->
            val intent = Intent(this, ComicDetailActivity::class.java).apply {
                putExtra("TITLE", series.title)
                putExtra("URL", series.url)
            }
            startActivity(intent)
        }
        binding.rvSearchResults.layoutManager = LinearLayoutManager(this)
        binding.rvSearchResults.adapter = searchAdapter

        libraryAdapter = LibraryAdapter(
            items = offlineList,
            onOpen = { chapter ->
                val intent = Intent(this, ReaderActivity::class.java).apply {
                    putExtra("TITLE", chapter.title)
                    putExtra("CHAPTER_ID", chapter.id)
                    putExtra("OFFLINE_FOLDER", chapter.folderPath)
                }
                startActivity(intent)
            },
            onDelete = { chapter ->
                AlertDialog.Builder(this)
                    .setTitle("Xóa truyện")
                    .setMessage("Bạn có chắc muốn xóa '${chapter.title}' khỏi bộ nhớ máy?")
                    .setPositiveButton("Xóa") { _, _ ->
                        storage.deleteOfflineChapter(chapter.folderPath)
                        refreshOfflineLibrary()
                    }
                    .setNegativeButton("Hủy", null)
                    .show()
            }
        )
        binding.rvLibrary.layoutManager = LinearLayoutManager(this)
        binding.rvLibrary.adapter = libraryAdapter
    }

    private fun setupListeners() {
        binding.btnSearch.setOnClickListener {
            val query = binding.etSearch.text.toString().trim()
            if (query.isNotEmpty()) performSearch(query)
        }

        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val query = binding.etSearch.text.toString().trim()
                if (query.isNotEmpty()) performSearch(query)
                true
            } else false
        }

        binding.btnCrawlUrl.setOnClickListener {
            val url = binding.etDirectUrl.text.toString().trim()
            if (!url.startsWith("http")) {
                Toast.makeText(this, "Vui lòng dán đường link hợp lệ (bắt đầu bằng http/https)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(this, ComicDetailActivity::class.java).apply {
                putExtra("TITLE", "Truyện từ Link")
                putExtra("URL", url)
            }
            startActivity(intent)
        }

        binding.btnImportCbz.setOnClickListener {
            cbzPickerLauncher.launch(arrayOf("application/zip", "application/x-cbz", "application/octet-stream", "*/*"))
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_online -> {
                    binding.layoutOnline.visibility = View.VISIBLE
                    binding.layoutLibrary.visibility = View.GONE
                    true
                }
                R.id.nav_library -> {
                    binding.layoutOnline.visibility = View.GONE
                    binding.layoutLibrary.visibility = View.VISIBLE
                    refreshOfflineLibrary()
                    true
                }
                else -> false
            }
        }
    }

    private fun performSearch(query: String) {
        binding.progressOnline.visibility = View.VISIBLE
        binding.tvOnlineStatus.text = "Đang tìm kiếm '$query'..."
        lifecycleScope.launch {
            try {
                val results = ComicScraper.searchComics(query)
                searchResults.clear()
                searchResults.addAll(results)
                searchAdapter.notifyDataSetChanged()
                binding.tvOnlineStatus.text = if (results.isEmpty()) {
                    "Không tìm thấy kết quả cho '$query'. Thử từ khóa ngắn hơn (vd: Spider-Man)."
                } else {
                    "Tìm thấy ${results.size} bộ truyện Marvel/Comic:"
                }
            } catch (e: Exception) {
                binding.tvOnlineStatus.text = "Lỗi kết nối nguồn truyện: ${e.localizedMessage}"
            } finally {
                binding.progressOnline.visibility = View.GONE
            }
        }
    }

    private fun refreshOfflineLibrary() {
        val chapters = storage.listOfflineChapters()
        offlineList.clear()
        offlineList.addAll(chapters)
        libraryAdapter.notifyDataSetChanged()
        binding.tvLibraryEmpty.visibility = if (offlineList.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun importCbzFile(uri: Uri) {
        val fileName = getFileNameFromUri(uri)
        Toast.makeText(this, "Đang giải nén $fileName...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val imported = storage.importCbzFromUri(uri, fileName)
                refreshOfflineLibrary()
                Toast.makeText(
                    this@MainActivity,
                    "Đã nhập xong '${imported.title}' (${imported.pageCount} trang)",
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Lỗi nhập CBZ: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun getFileNameFromUri(uri: Uri): String {
        var name = "Marvel_Comic.cbz"
        val cursor: Cursor? = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = it.getString(idx)
            }
        }
        return name
    }

    private class SearchAdapter(
        private val items: List<ComicSeries>,
        private val onClick: (ComicSeries) -> Unit
    ) : RecyclerView.Adapter<SearchAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvTitle: TextView = v.findViewById(R.id.tvComicTitle)
            val tvUrl: TextView = v.findViewById(R.id.tvComicUrl)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_comic_search, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.tvUrl.text = item.url
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount() = items.size
    }

    private class LibraryAdapter(
        private val items: List<OfflineChapter>,
        private val onOpen: (OfflineChapter) -> Unit,
        private val onDelete: (OfflineChapter) -> Unit
    ) : RecyclerView.Adapter<LibraryAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivCover: ImageView = v.findViewById(R.id.ivCover)
            val tvTitle: TextView = v.findViewById(R.id.tvLibTitle)
            val tvMeta: TextView = v.findViewById(R.id.tvLibMeta)
            val tvProgress: TextView = v.findViewById(R.id.tvLibProgress)
            val btnDelete: Button = v.findViewById(R.id.btnDeleteChapter)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_library_comic, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.tvMeta.text = "${item.pageCount} trang • Đọc Offline"
            holder.tvProgress.text = "Đang đọc: Trang ${item.lastReadPage + 1}/${item.pageCount}"
            holder.ivCover.load(File(item.coverPath)) {
                crossfade(true)
            }
            holder.itemView.setOnClickListener { onOpen(item) }
            holder.btnDelete.setOnClickListener { onDelete(item) }
        }

        override fun getItemCount() = items.size
    }
}
