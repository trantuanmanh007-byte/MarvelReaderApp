package com.manh.marvelreader.translator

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
import kotlin.math.max
import kotlin.math.min

/**
 * Pipeline tự động Việt hóa trang truyện tranh Offline hoàn toàn trên thiết bị:
 * 1. Google ML Kit OCR nhận diện khối chữ & tọa độ bóng thoại.
 * 2. Google ML Kit On-Device Translation dịch Anh -> Việt (không tốn phí API).
 * 3. Lấy mẫu màu nền xung quanh bóng thoại + vẽ chữ tiếng Việt tự động ngắt dòng & co giãn vừa khung.
 */
object ComicTranslator {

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

    @Volatile
    var isModelReady: Boolean = false
        private set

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

    suspend fun translateComicPage(sourceBitmap: Bitmap): Bitmap = withContext(Dispatchers.Default) {
        if (!isModelReady) {
            val ok = ensureModelDownloaded()
            if (!ok) return@withContext sourceBitmap
        }

        val inputImage = InputImage.fromBitmap(sourceBitmap, 0)
        val visionText = recognizer.process(inputImage).await()

        val resultBitmap = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(resultBitmap)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        for (block in visionText.textBlocks) {
            val rawBox = block.boundingBox ?: continue

            // Chuẩn hóa đoạn thoại comic (comic viết IN HOA hết -> chuyển về dạng thường để dịch mượt hơn)
            val cleanedText = normalizeComicText(block.text)
            if (cleanedText.length < 2) continue

            // Bỏ qua các khối chỉ chứa ký hiệu hoặc quá nhỏ
            if (rawBox.width() < 24 || rawBox.height() < 16) continue

            val translated = try {
                translator.translate(cleanedText).await().trim()
            } catch (e: Exception) {
                continue
            }

            if (translated.isBlank()) continue

            // Mở rộng nhẹ khung nền để che kín viền chữ tiếng Anh cũ
            val padX = max(6, (rawBox.width() * 0.08f).toInt())
            val padY = max(5, (rawBox.height() * 0.08f).toInt())
            val expandedBox = Rect(
                max(0, rawBox.left - padX),
                max(0, rawBox.top - padY),
                min(resultBitmap.width, rawBox.right + padX),
                min(resultBitmap.height, rawBox.bottom + padY)
            )

            // Lấy màu nền phù hợp (trắng cho bóng thoại thường, hoặc màu hộp thoại dẫn chuyện)
            val bubbleBgColor = sampleBubbleBackgroundColor(sourceBitmap, expandedBox)
            bgPaint.color = bubbleBgColor

            // Chọn màu chữ tương phản với nền
            textPaint.color = if (isDarkColor(bubbleBgColor)) Color.WHITE else Color.rgb(20, 20, 24)

            // Vẽ nền bo góc che chữ gốc
            val rectF = RectF(expandedBox)
            val cornerRadius = min(expandedBox.width(), expandedBox.height()) * 0.18f
            canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, bgPaint)

            // Tự động căn cỡ chữ để tiếng Việt nằm gọn gàng trong khung thoại
            drawAutoFitText(canvas, translated.uppercase(), expandedBox, textPaint)
        }

        resultBitmap
    }

    private fun normalizeComicText(raw: String): String {
        val merged = raw
            .replace("-\n", "")
            .replace("\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        // Nếu toàn bộ là chữ IN HOA (đặc trưng comic Mỹ), chuyển sang chữ thường đầu câu để ML Kit dịch chính xác hơn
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
        var rSum = 0
        var gSum = 0
        var bSum = 0
        var count = 0

        for ((x, y) in points) {
            val cx = x.coerceIn(0, bitmap.width - 1)
            val cy = y.coerceIn(0, bitmap.height - 1)
            val pixel = bitmap.getPixel(cx, cy)
            val lum = (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel))
            // Ưu tiên các điểm sáng (tránh lấy trúng nét vẽ đen)
            if (lum > 140) {
                rSum += Color.red(pixel)
                gSum += Color.green(pixel)
                bSum += Color.blue(pixel)
                count++
            }
        }
        return if (count > 0) {
            Color.rgb(rSum / count, gSum / count, bSum / count)
        } else {
            Color.rgb(250, 249, 244) // Trắng ngà comic mặc định
        }
    }

    private fun isDarkColor(color: Int): Boolean {
        val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return lum < 115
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

            if (layout.height <= availableHeight || textSize <= 10f) {
                break
            }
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
