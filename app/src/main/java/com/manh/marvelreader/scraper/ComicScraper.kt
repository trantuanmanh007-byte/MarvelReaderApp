package com.manh.marvelreader.scraper

import com.manh.marvelreader.model.ComicChapter
import com.manh.marvelreader.model.ComicSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.net.URLEncoder

object ComicScraper {

    private const val BASE_URL = "https://readallcomics.com"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    suspend fun searchComics(query: String): List<ComicSeries> = withContext(Dispatchers.IO) {
        val results = mutableListOf<ComicSeries>()
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = "$BASE_URL/?story=$encoded&s=&type=comic"

        try {
            val doc = Jsoup.connect(searchUrl)
                .userAgent(USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9,vi;q=0.8")
                .header("Sec-Ch-Ua", "\"Chromium\";v=\"122\", \"Not(A:Brand\";v=\"24\", \"Google Chrome\";v=\"122\"")
                .header("Sec-Ch-Ua-Mobile", "?0")
                .header("Sec-Ch-Ua-Platform", "\"Windows\"")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Sec-Fetch-User", "?1")
                .header("Upgrade-Insecure-Requests", "1")
                .referrer("https://www.google.com/")
                .followRedirects(true)
                .timeout(25_000)
                .get()

            val links = doc.select("ul.list-story li a, .list-story a, article a")
            val seen = HashSet<String>()
            for (a in links) {
                val href = a.absUrl("href").trim()
                val title = a.attr("title").ifBlank { a.text() }.trim()
                if (href.startsWith("http") &&
                    title.length > 2 &&
                    (href.contains("/category/") || href.contains(BASE_URL)) &&
                    !href.contains("#") &&
                    seen.add(href)
                ) {
                    results.add(ComicSeries(title = title, url = href))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            throw e
        }
        results
    }

    suspend fun fetchChapters(seriesUrl: String): List<ComicChapter> = withContext(Dispatchers.IO) {
        val chapters = mutableListOf<ComicChapter>()
        val doc = Jsoup.connect(seriesUrl)
            .userAgent(USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .referrer(BASE_URL)
            .followRedirects(true)
            .timeout(25_000)
            .get()

        val links = doc.select("ul.list-story li a, .list-story a")
        val seen = HashSet<String>()
        for (a in links) {
            val href = a.absUrl("href").trim()
            val title = a.attr("title").ifBlank { a.text() }.trim()
            if (href.startsWith("http") && title.isNotBlank() && seen.add(href)) {
                chapters.add(ComicChapter(title = title, url = href))
            }
        }

        if (chapters.isEmpty()) {
            val pageTitle = doc.title().ifBlank { "Chapter" }
            chapters.add(ComicChapter(title = pageTitle, url = seriesUrl))
        }
        chapters
    }

    suspend fun fetchChapterImages(chapterUrl: String): List<String> = withContext(Dispatchers.IO) {
        val imageUrls = mutableListOf<String>()
        val doc = Jsoup.connect(chapterUrl)
            .userAgent(USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .referrer(BASE_URL)
            .followRedirects(true)
            .timeout(30_000)
            .get()

        val selectors = listOf(
            "center img",
            "div.reading-content img",
            "div.chapter-container img",
            "div#readerarea img",
            "div.entry-content img",
            "img"
        )

        val seen = HashSet<String>()
        for (selector in selectors) {
            val imgs = doc.select(selector)
            for (img in imgs) {
                val rawUrl = img.absUrl("data-src")
                    .ifBlank { img.absUrl("data-lazy-src") }
                    .ifBlank { img.absUrl("src") }
                    .trim()

                if (isValidComicImageUrl(rawUrl) && seen.add(rawUrl)) {
                    imageUrls.add(rawUrl)
                }
            }
            if (imageUrls.size >= 3) break
        }

        imageUrls
    }

    private fun isValidComicImageUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        val lower = url.lowercase()
        val blocked = listOf(
            "logo", "banner", "avatar", "icon", "favicon",
            "spinner", "loading", "ads", "doubleclick", "gravatar", ".svg", ".gif"
        )
        if (blocked.any { lower.contains(it) }) return false
        return lower.contains(".jpg") ||
            lower.contains(".jpeg") ||
            lower.contains(".png") ||
            lower.contains(".webp") ||
            lower.contains("blogspot.com") ||
            lower.contains("googleusercontent.com")
    }
}
