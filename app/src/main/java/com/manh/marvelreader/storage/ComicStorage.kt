package com.manh.marvelreader.storage

import android.content.Context
import android.net.Uri
import com.manh.marvelreader.model.OfflineChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class ComicStorage(private val context: Context) {

    private val prefs = context.getSharedPreferences("marvel_reader_prefs", Context.MODE_PRIVATE)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getComicsRootDir(): File {
        val dir = File(context.filesDir, "offline_comics")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getTranslationCacheDir(): File {
        val dir = File(context.cacheDir, "translated_pages")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun saveLastReadPage(chapterId: String, pageIndex: Int) {
        prefs.edit().putInt("last_page_$chapterId", pageIndex).apply()
    }

    fun getLastReadPage(chapterId: String): Int {
        return prefs.getInt("last_page_$chapterId", 0)
    }

    fun listOfflineChapters(): List<OfflineChapter> {
        val root = getComicsRootDir()
        val folders = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }
            ?: return emptyList()

        val result = mutableListOf<OfflineChapter>()
        for (folder in folders) {
            val pages = getSortedImageFiles(folder)
            if (pages.isEmpty()) continue
            val titleFile = File(folder, "title.txt")
            val displayTitle = if (titleFile.exists()) titleFile.readText().trim() else folder.name
            result.add(
                OfflineChapter(
                    id = folder.name,
                    title = displayTitle,
                    folderPath = folder.absolutePath,
                    coverPath = pages.first().absolutePath,
                    pageCount = pages.size,
                    lastReadPage = getLastReadPage(folder.name)
                )
            )
        }
        return result
    }

    fun getSortedImageFiles(folder: File): List<File> {
        return folder.listFiles()
            ?.filter {
                it.isFile && (
                    it.name.endsWith(".jpg", true) ||
                        it.name.endsWith(".jpeg", true) ||
                        it.name.endsWith(".png", true) ||
                        it.name.endsWith(".webp", true)
                    )
            }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    fun deleteOfflineChapter(folderPath: String) {
        val dir = File(folderPath)
        if (dir.exists()) dir.deleteRecursively()
    }

    suspend fun downloadChapter(
        title: String,
        imageUrls: List<String>,
        onProgress: (downloaded: Int, total: Int) -> Unit
    ): OfflineChapter = withContext(Dispatchers.IO) {
        val slug = title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(50) + "_" + (System.currentTimeMillis() % 10000)
        val chapterDir = File(getComicsRootDir(), slug)
        chapterDir.mkdirs()
        File(chapterDir, "title.txt").writeText(title)

        var successCount = 0
        imageUrls.forEachIndexed { index, url ->
            val outFile = File(chapterDir, String.format("page_%04d.jpg", index + 1))
            try {
                val request = Request.Builder()
                    .url(url)
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36"
                    )
                    .header("Referer", "https://readallcomics.com/")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        response.body?.byteStream()?.use { input ->
                            FileOutputStream(outFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                        successCount++
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            withContext(Dispatchers.Main) {
                onProgress(index + 1, imageUrls.size)
            }
        }

        val pages = getSortedImageFiles(chapterDir)
        if (pages.isEmpty() || successCount == 0) {
            chapterDir.deleteRecursively()
            throw IllegalStateException("Không tải được ảnh nào từ nguồn này.")
        }

        OfflineChapter(
            id = chapterDir.name,
            title = title,
            folderPath = chapterDir.absolutePath,
            coverPath = pages.first().absolutePath,
            pageCount = pages.size,
            lastReadPage = 0
        )
    }

    /**
     * Nhập file truyện tranh .CBZ (ZIP) theo luồng trực tiếp ra ổ nhớ, giải nén an toàn
     */
    suspend fun importCbzFromUri(uri: Uri, displayName: String): OfflineChapter = withContext(Dispatchers.IO) {
        val cleanTitle = displayName.substringBeforeLast(".")
        val slug = cleanTitle.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(50) + "_" + (System.currentTimeMillis() % 10000)
        val chapterDir = File(getComicsRootDir(), slug)
        chapterDir.mkdirs()
        File(chapterDir, "title.txt").writeText(cleanTitle)

        val buffer = ByteArray(32 * 1024)
        var count = 1

        context.contentResolver.openInputStream(uri)?.let { rawIn ->
            BufferedInputStream(rawIn).use { bis ->
                ZipInputStream(bis).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val entryName = entry.name
                            val simpleName = File(entryName).name.lowercase()
                            if (!simpleName.startsWith(".") && !entryName.contains("__MACOSX") && (
                                simpleName.endsWith(".jpg") ||
                                simpleName.endsWith(".jpeg") ||
                                simpleName.endsWith(".png") ||
                                simpleName.endsWith(".webp")
                            )) {
                                val ext = simpleName.substringAfterLast(".", "jpg")
                                val outFile = File(chapterDir, String.format("page_%04d.%s", count++, ext))
                                FileOutputStream(outFile).use { fos ->
                                    var bytesRead: Int
                                    while (zis.read(buffer).also { bytesRead = it } != -1) {
                                        fos.write(buffer, 0, bytesRead)
                                    }
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        } ?: throw IllegalStateException("Không thể mở file CBZ này.")

        val pages = getSortedImageFiles(chapterDir)
        if (pages.isEmpty()) {
            chapterDir.deleteRecursively()
            throw IllegalStateException("File CBZ không chứa ảnh truyện hợp lệ.")
        }

        OfflineChapter(
            id = chapterDir.name,
            title = cleanTitle,
            folderPath = chapterDir.absolutePath,
            coverPath = pages.first().absolutePath,
            pageCount = pages.size,
            lastReadPage = 0
        )
    }
}
