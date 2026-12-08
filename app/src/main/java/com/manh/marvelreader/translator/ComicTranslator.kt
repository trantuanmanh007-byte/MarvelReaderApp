package com.manh.marvelreader.translator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

object ComicTranslator {

    data class SpokenItem(
        val text: String,
        val relY: Float = 0f
    )

    data class ComicPageResult(
        val bitmap: Bitmap,
        val spokenItems: List<SpokenItem> = emptyList()
    )

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val translator: Translator by lazy {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
        Translation.getClient(options)
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    var isModelReady: Boolean = false
        private set

    private val marvelGlossary = mapOf(
        "IRON MAN" to "Iron Man",
        "SPIDER-MAN" to "Spider-Man",
        "SPIDEY" to "Spidey",
        "CAPTAIN AMERICA" to "Captain America",
        "CAP" to "Cap",
        "AVENGERS" to "Avengers",
        "THOR" to "Thor",
        "HULK" to "Hulk",
        "WOLVERINE" to "Wolverine",
        "DEADPOOL" to "Deadpool",
        "TONY" to "Tony",
        "STARK" to "Stark",
        "PETER" to "Peter",
        "PARKER" to "Parker",
        "S.H.I.E.L.D." to "S.H.I.E.L.D.",
        "SHIELD" to "S.H.I.E.L.D.",
        "HYDRA" to "Hydra",
        "THANOS" to "Thanos",
        "LOKI" to "Loki",
        "WAKANDA" to "Wakanda"
    )

    suspend fun ensureModelDownloaded(): Boolean = withContext(Dispatchers.IO) {
        try {
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).await()
            isModelReady = true
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    suspend fun translateComicPage(context: Context, sourceBitmap: Bitmap): ComicPageResult = withContext(Dispatchers.Default) {
        val inputImage = InputImage.fromBitmap(sourceBitmap, 0)
        val visionText = recognizer.process(inputImage).await()

        val validBlocks = visionText.textBlocks
            .filter { block ->
                val box = block.boundingBox
                box != null && box.width() >= 24 && box.height() >= 16 && normalizeComicText(block.text).length >= 2
            }
            .sortedWith(compareBy({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))

        if (validBlocks.isEmpty()) return@withContext ComicPageResult(sourceBitmap, emptyList())

        val prefs = context.getSharedPreferences("marvel_reader_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()

        val rawTexts = validBlocks.map { normalizeComicText(it.text) }

        val translatedTexts: List<String> = if (apiKey.isNotBlank()) {
            try {
                translateWithGeminiBatch(apiKey, rawTexts)
            } catch (e: Exception) {
                translateWithMlKitFallback(rawTexts)
            }
        } else {
            translateWithMlKitFallback(rawTexts)
        }

        val spokenList = mutableListOf<SpokenItem>()
        val resultBitmap = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(resultBitmap)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        validBlocks.forEachIndexed { index, block ->
            val rawBox = block.boundingBox ?: return@forEachIndexed
            val translated = translatedTexts.getOrNull(index)?.trim().orEmpty()
            if (translated.isBlank()) return@forEachIndexed

            val relY = rawBox.centerY().toFloat() / sourceBitmap.height.coerceAtLeast(1).toFloat()
            spokenList.add(SpokenItem(text = translated, relY = relY))

            val padX = max(6, (rawBox.width() * 0.08f).toInt())
            val padY = max(5, (rawBox.height() * 0.08f).toInt())
            val expandedBox = Rect(
                max(0, rawBox.left - padX),
                max(0, rawBox.top - padY),
                min(resultBitmap.width, rawBox.right + padX),
                min(resultBitmap.height, rawBox.bottom + padY)
            )

            val bubbleBgColor = sampleBubbleBackgroundColor(sourceBitmap, expandedBox)
            bgPaint.color = bubbleBgColor
            textPaint.color = if (isDarkColor(bubbleBgColor)) Color.WHITE else Color.rgb(20, 20, 24)

            val rectF = RectF(expandedBox)
            val cornerRadius = min(expandedBox.width(), expandedBox.height()) * 0.18f
            canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, bgPaint)

            drawAutoFitText(canvas, translated.uppercase(), expandedBox, textPaint)
        }

        ComicPageResult(resultBitmap, spokenList)
    }

    private suspend fun translateWithGeminiBatch(apiKey: String, texts: List<String>): List<String> = withContext(Dispatchers.IO) {
        val prompt = StringBuilder()
        prompt.append("Bạn là dịch giả truyện tranh Marvel chuyên nghiệp sang tiếng Việt.\n")
        prompt.append("Dịch danh sách các câu thoại comic sau đây sang tiếng Việt tự nhiên, giữ nguyên chất ngầu của truyện tranh Marvel:\n")
        prompt.append("- Giữ nguyên tên riêng nhân vật siêu anh hùng (Iron Man, Spider-Man, Cap, Tony Stark, Peter Parker, SHIELD, v.v.).\n")
        prompt.append("- Các câu này cùng nằm trên một trang truyện, hãy dịch ăn khớp ngữ cảnh đối thoại giữa các nhân vật.\n")
        prompt.append("- CHỈ trả về đúng 1 mảng JSON chứa các chuỗi kết quả tương ứng theo thứ tự, không kèm giải thích. Ví dụ: [\"Câu 1\", \"Câu 2\"]\n\n")

        val jsonInput = JSONArray(texts)
        prompt.append(jsonInput.toString())

        val requestBodyJson = JSONObject().apply {
            val parts = JSONArray().put(JSONObject().put("text", prompt.toString()))
            val contents = JSONArray().put(JSONObject().put("parts", parts))
            put("contents", contents)
            put("generationConfig", JSONObject().put("temperature", 0.3))
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(requestBodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("Gemini API error code: ${response.code}")
            val respString = response.body?.string().orEmpty()
            val jsonObj = JSONObject(respString)
            val candidateText = jsonObj.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")

            val cleanJson = candidateText.substringAfter("[").substringBeforeLast("]")
            val parsedArray = JSONArray("[$cleanJson]")
            val result = mutableListOf<String>()
            for (i in 0 until parsedArray.length()) {
                result.add(parsedArray.getString(i))
            }
            if (result.size == texts.size) result else translateWithMlKitFallback(texts)
        }
    }

    private suspend fun translateWithMlKitFallback(texts: List<String>): List<String> {
        if (!isModelReady) ensureModelDownloaded()
        return texts.map { text ->
            try {
                var translated = translator.translate(text).await()
                marvelGlossary.forEach { (en, vi) ->
                    translated = translated.replace(Regex("(?i)\\b$en\\b"), vi)
                }
                translated
            } catch (e: Exception) {
                text
            }
        }
    }

    private fun normalizeComicText(raw: String): String {
        val merged = raw
            .replace("-\n", "")
            .replace("\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (merged == merged.uppercase()) {
            merged.lowercase().replaceFirstChar { it.uppercase() }
        } else {
            merged
        }
    }

    private fun sampleBubbleBackgroundColor(bitmap: Bitmap, box: Rect): Int {
        val points = listOf(
            box.left + 2 to box.top + 2,
            box.right - 2 to box.top + 2,
            box.left + 2 to box.bottom - 2,
            box.right - 2 to box.bottom - 2
        )
        var rSum = 0; var gSum = 0; var bSum = 0; var count = 0
        for ((x, y) in points) {
            val cx = x.coerceIn(0, bitmap.width - 1)
            val cy = y.coerceIn(0, bitmap.height - 1)
            val pixel = bitmap.getPixel(cx, cy)
            val lum = (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel))
            if (lum > 140) {
                rSum += Color.red(pixel); gSum += Color.green(pixel); bSum += Color.blue(pixel)
                count++
            }
        }
        return if (count > 0) Color.rgb(rSum / count, gSum / count, bSum / count) else Color.rgb(250, 249, 244)
    }

    private fun isDarkColor(color: Int): Boolean {
        return (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) < 115
    }

    private fun drawAutoFitText(canvas: Canvas, text: String, box: Rect, paint: TextPaint) {
        val availableWidth = max(16, box.width() - 8)
        val availableHeight = max(16, box.height() - 6)
        var textSize = min(40f, max(12f, availableHeight * 0.35f))
        var layout: StaticLayout

        while (true) {
            paint.textSize = textSize
            layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, availableWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.05f)
                .setIncludePad(false)
                .build()

            if (layout.height <= availableHeight || textSize <= 10f) break
            textSize -= 1.5f
        }

        canvas.save()
        val dx = box.left + (box.width() - availableWidth) / 2f
        val dy = box.top + max(2f, (box.height() - layout.height) / 2f)
        canvas.translate(dx, dy)
        layout.draw(canvas)
        canvas.restore()
    }
}
