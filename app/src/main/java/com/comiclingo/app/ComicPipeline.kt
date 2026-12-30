package com.comiclingo.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ComicPipeline {
    private const val MAX_CACHE_SIZE = 400
    private val translationCache = object : LinkedHashMap<String, String>(MAX_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_CACHE_SIZE
    }

    private val sfxRegex = Regex("^[A-Z!?.*-]{1,6}$")

    fun createTranslator(): Translator {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.PERSIAN)
            .build()
        return Translation.getClient(options)
    }

    fun recordError(context: Context, tag: String, throwable: Throwable) {
        val line = "${System.currentTimeMillis()} [$tag] ${throwable.javaClass.simpleName}: ${throwable.message ?: "unknown"}"
        runCatching {
            val logFile = File(context.filesDir, "comiclingo_errors.log")
            val prev = if (logFile.exists()) logFile.readText().takeLast(4000) else ""
            logFile.writeText(if (prev.isBlank()) line else "$prev\n$line")
        }
    }

    fun readLastError(context: Context): String? {
        val logFile = File(context.filesDir, "comiclingo_errors.log")
        if (!logFile.exists()) return null
        return logFile.readText().lineSequence().lastOrNull()?.takeIf { it.isNotBlank() }
    }

    fun prepareBitmapForOcr(source: Bitmap, maxSide: Int = 1920): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= maxSide) return source
        val scale = maxSide.toFloat() / longest.toFloat()
        val targetW = max(1, (source.width * scale).roundToInt())
        val targetH = max(1, (source.height * scale).roundToInt())
        return Bitmap.createScaledBitmap(source, targetW, targetH, true)
    }

    suspend fun recognizeAndTranslate(
        context: Context,
        bitmap: Bitmap,
        translator: Translator,
        skipSfx: Boolean = true
    ): List<TranslatedBubble> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val result: Text = try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        } finally {
            recognizer.close()
        }

        val merged = mergeBubbles(result.textBlocks, bitmap.width, bitmap.height, skipSfx)
        val output = ArrayList<TranslatedBubble>(merged.size)

        for (block in merged) {
            val cleaned = cleanEnglishText(block.text)
            if (cleaned.length < 2) continue

            val translated = synchronized(translationCache) { translationCache[cleaned] }
                ?: run {
                    val text = translator.translate(cleaned).await().trim()
                    if (text.isNotBlank()) {
                        synchronized(translationCache) { translationCache[cleaned] = text }
                    }
                    text
                }

            if (translated.isBlank()) continue

            val eraseRects = block.lineRects.map { r ->
                Rect(
                    (r.left - 8).coerceAtLeast(0),
                    (r.top - 5).coerceAtLeast(0),
                    (r.right + 8).coerceAtMost(bitmap.width),
                    (r.bottom + 5).coerceAtMost(bitmap.height)
                )
            }
            output += TranslatedBubble(translated, block.rect, eraseRects)
        }
        return output
    }

    fun renderTranslatedBitmap(
        source: Bitmap,
        bubbles: List<TranslatedBubble>,
        comicTypeface: Typeface? = null
    ): Bitmap {
        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val baseFont = comicTypeface ?: Typeface.create("sans-serif", Typeface.BOLD)

        val erasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val featherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            maskFilter = BlurMaskFilter(12f, BlurMaskFilter.Blur.NORMAL)
        }
        val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }

        for (item in bubbles) {
            val bgColor = sampleBackgroundColor(source, item.blockRect)
            val isLight = luminance(bgColor) > 155.0
            val uniformity = bubbleUniformity(source, item.blockRect, bgColor)

            // 1) پاک‌سازی حروف انگلیسی؛ اگر پس‌زمینه خیلی شلوغ باشد، به جای لکه از کادر تمیز استفاده می‌شود
            if (uniformity >= 0.45f) {
                erasePaint.color = bgColor
                featherPaint.color = Color.argb(
                    195,
                    Color.red(bgColor),
                    Color.green(bgColor),
                    Color.blue(bgColor)
                )
                for (rect in item.eraseRects) {
                    canvas.drawRect(rect, featherPaint)
                    canvas.drawRoundRect(
                        rect.left.toFloat(),
                        rect.top.toFloat(),
                        rect.right.toFloat(),
                        rect.bottom.toFloat(),
                        16f,
                        16f,
                        erasePaint
                    )
                }
            }

            val boxWidth = max(130, item.blockRect.width() + 30)
                .coerceAtMost((out.width * 0.84f).roundToInt())
            val centerX = item.blockRect.centerX()
            val left = (centerX - boxWidth / 2).coerceIn(14, max(14, out.width - boxWidth - 14))
            val top = (item.blockRect.top - 8).coerceIn(14, max(14, out.height - 76))
            val maxHeight = max(item.blockRect.height() + 28, 86)

            val textColor = if (isLight) Color.parseColor("#111318") else Color.parseColor("#F8FAFC")
            val startSize = (item.blockRect.height() * 0.25f).coerceIn(20f, 44f)
            val layout = fitPersianLayout(
                text = item.text,
                maxWidth = max(90, boxWidth - 22),
                maxHeight = maxHeight,
                startSizePx = startSize,
                textColor = textColor,
                typeface = baseFont
            )

            val cardLeft = (left - 8).toFloat()
            val cardTop = (top - 6).toFloat()
            val cardRight = (left + layout.width + 18).coerceAtMost(out.width - 10).toFloat()
            val cardBottom = (top + layout.height + 14).coerceAtMost(out.height - 10).toFloat()

            val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = when {
                    uniformity < 0.45f && isLight -> Color.argb(242, 252, 250, 245)
                    uniformity < 0.45f -> Color.argb(236, 18, 20, 28)
                    isLight -> Color.argb(190, 255, 255, 255)
                    else -> Color.argb(180, 18, 20, 28)
                }
            }
            canvas.drawRoundRect(cardLeft, cardTop, cardRight, cardBottom, 24f, 24f, cardPaint)

            if (uniformity < 0.45f) {
                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2.5f
                    color = if (isLight) Color.argb(130, 25, 28, 36) else Color.argb(120, 255, 255, 255)
                }
                canvas.drawRoundRect(cardLeft, cardTop, cardRight, cardBottom, 24f, 24f, borderPaint)
            } else {
                // جلوگیری از هم‌پوشانی هاله با حروف مجاور در لبه‌ها
                val edgeGuard = Paint(clearPaint)
                edgeGuard.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
            }

            canvas.save()
            canvas.translate((left + 5).toFloat(), (top + 2).toFloat())
            layout.draw(canvas)
            canvas.restore()
        }
        return out
    }

    fun saveBitmapToGallery(context: Context, bitmap: Bitmap, prefix: String = "ComicLingo"): Boolean {
        val fileName = "${prefix}_${System.currentTimeMillis()}.png"
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ComicLingo")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching false
                context.contentResolver.openOutputStream(uri)?.use { out: OutputStream ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "ComicLingo"
                ).apply { mkdirs() }
                val file = File(dir, fileName)
                file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 95, out) }
                true
            }
        }.getOrDefault(false)
    }

    private fun mergeBubbles(
        blocks: List<Text.TextBlock>,
        width: Int,
        height: Int,
        skipSfx: Boolean
    ): List<MergedBlock> {
        val raw = blocks.mapNotNull { block ->
            val box = block.boundingBox ?: return@mapNotNull null
            val txt = block.text.trim()
            if (txt.isBlank()) return@mapNotNull null
            if (box.bottom < (height * 0.03f) && txt.length <= 6) return@mapNotNull null
            if (skipSfx && txt.length <= 5 && sfxRegex.matches(txt.uppercase())) return@mapNotNull null
            val lines = block.lines.mapNotNull { it.boundingBox }.ifEmpty { listOf(box) }
            MergedBlock(Rect(box), txt, lines.map { Rect(it) }.toMutableList())
        }.sortedWith(compareBy({ it.rect.top / 48 }, { it.rect.left }))

        val merged = mutableListOf<MergedBlock>()
        val maxVGap = (height * 0.024f).roundToInt()
        val maxHShift = (width * 0.09f).roundToInt()

        for (current in raw) {
            val idx = merged.indexOfFirst { existing ->
                val vGap = current.rect.top - existing.rect.bottom
                val hOverlap = min(existing.rect.right, current.rect.right) -
                    max(existing.rect.left, current.rect.left)
                val centerDiff = abs(existing.rect.centerX() - current.rect.centerX())
                vGap in -18..maxVGap && (hOverlap > 0 || centerDiff <= maxHShift)
            }
            if (idx >= 0) {
                val target = merged[idx]
                target.rect.union(current.rect)
                target.text = "${target.text} ${current.text}"
                target.lineRects.addAll(current.lineRects)
            } else {
                merged += current
            }
        }
        return merged
    }

    private fun cleanEnglishText(raw: String): String =
        raw.replace("-\n", "")
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun sampleBackgroundColor(bitmap: Bitmap, rect: Rect): Int {
        val l = rect.left.coerceIn(0, bitmap.width - 1)
        val t = rect.top.coerceIn(0, bitmap.height - 1)
        val r = rect.right.coerceIn(l + 1, bitmap.width)
        val b = rect.bottom.coerceIn(t + 1, bitmap.height)

        var sumR = 0L; var sumG = 0L; var sumB = 0L; var count = 0
        val stepX = max(1, (r - l) / 14)
        val stepY = max(1, (b - t) / 14)
        var x = l
        while (x < r) {
            var y = t
            while (y < b) {
                val c = bitmap.getPixel(x, y)
                if (luminance(c) > 110.0) {
                    sumR += Color.red(c)
                    sumG += Color.green(c)
                    sumB += Color.blue(c)
                    count++
                }
                y += stepY
            }
            x += stepX
        }
        return if (count > 0) {
            Color.rgb((sumR / count).toInt(), (sumG / count).toInt(), (sumB / count).toInt())
        } else {
            Color.WHITE
        }
    }

    private fun bubbleUniformity(bitmap: Bitmap, rect: Rect, bgColor: Int): Float {
        val l = rect.left.coerceIn(0, bitmap.width - 1)
        val t = rect.top.coerceIn(0, bitmap.height - 1)
        val r = rect.right.coerceIn(l + 1, bitmap.width)
        val b = rect.bottom.coerceIn(t + 1, bitmap.height)
        val bgLum = luminance(bgColor)

        var similar = 0; var total = 0
        val stepX = max(1, (r - l) / 10)
        val stepY = max(1, (b - t) / 10)
        var x = l
        while (x < r) {
            var y = t
            while (y < b) {
                val c = bitmap.getPixel(x, y)
                val lum = luminance(c)
                if (lum > 110.0 && abs(lum - bgLum) < 42.0) similar++
                total++
                y += stepY
            }
            x += stepX
        }
        return if (total == 0) 0f else similar.toFloat() / total.toFloat()
    }

    private fun luminance(color: Int): Double =
        0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)

    private fun fitPersianLayout(
        text: String,
        maxWidth: Int,
        maxHeight: Int,
        startSizePx: Float,
        textColor: Int,
        typeface: Typeface
    ): StaticLayout {
        var low = 16f
        var high = max(18f, startSizePx)
        var best = buildStaticLayout(text, maxWidth, high, textColor, typeface)

        repeat(7) {
            val mid = (low + high) * 0.5f
            val candidate = buildStaticLayout(text, maxWidth, mid, textColor, typeface)
            if (candidate.height <= maxHeight) {
                best = candidate
                low = mid
            } else {
                high = mid
            }
        }
        return best
    }

    private fun buildStaticLayout(
        text: String,
        maxWidth: Int,
        sizePx: Float,
        textColor: Int,
        typeface: Typeface
    ): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            textSize = sizePx
            this.typeface = typeface
        }
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, maxWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
            .setLineSpacing(3f, 1.08f)
            .setIncludePad(false)
            .build()
    }

    private data class MergedBlock(
        val rect: Rect,
        var text: String,
        val lineRects: MutableList<Rect>
    )

    data class TranslatedBubble(
        val text: String,
        val blockRect: Rect,
        val eraseRects: List<Rect>
    )
}
