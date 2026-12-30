package com.comiclingo.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ScreenCaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var windowManager: WindowManager? = null
    private var bubble: TextView? = null
    private var overlayRoot: FrameLayout? = null
    private var translator: Translator? = null

    private var modelReady = false
    private var processing = false
    private var autoDetect = false
    private var lastFingerprint: Long? = null
    private var lastChangeAt = 0L
    private var lastAutoTranslationAt = 0L
    private var screenWidth = 0
    private var screenHeight = 0
    private var densityDpi = 0

    private val frameListener = ImageReader.OnImageAvailableListener { reader ->
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image != null) {
            try {
                val now = System.currentTimeMillis()
                if (autoDetect && modelReady && !processing && now - lastAutoTranslationAt > 3000) {
                    val fingerprint = fingerprint(image)
                    val previous = lastFingerprint
                    lastFingerprint = fingerprint
                    if (previous != null && previous != fingerprint) {
                        lastChangeAt = now
                    } else if (previous != null && lastChangeAt > 0L &&
                        now - lastChangeAt > 1100 && now - lastAutoTranslationAt > 4500
                    ) {
                        lastAutoTranslationAt = now
                        lastChangeAt = 0L
                        val bitmap = imageToBitmap(image)
                        mainHandler.post { translateBitmap(bitmap) }
                    }
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopSelf() }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        initTranslator()
    }

    private fun initTranslator() {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.PERSIAN)
            .build()
        val client = Translation.getClient(options)
        translator = client
        scope.launch {
            try {
                updateBubbleLabel("آماده‌سازی...")
                client.downloadModelIfNeeded().await()
                modelReady = true
                updateBubbleLabel()
            } catch (_: Exception) {
                modelReady = false
                updateBubbleLabel("نیاز به اینترنت")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ComicLingo فعال است")
            .setContentText("برای ترجمه کمیک دکمه شناور را لمس کن.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (projection == null) {
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            @Suppress("DEPRECATION")
            val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
            if (data == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            try {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projection = manager.getMediaProjection(resultCode, data)
                projection?.registerCallback(projectionCallback, mainHandler)
                setupCapture()
                addFloatingButton()
            } catch (_: Exception) {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun setupCapture() {
        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        densityDpi = metrics.densityDpi
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
        imageReader?.setOnImageAvailableListener(frameListener, mainHandler)
        virtualDisplay = projection?.createVirtualDisplay(
            "ComicLingoScreen", screenWidth, screenHeight, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, mainHandler
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addFloatingButton() {
        val button = TextView(this).apply {
            text = if (modelReady) "ترجمه" else "آماده‌سازی..."
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(28, 16, 28, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6161821"))
                cornerRadius = 999f
                setStroke(2, Color.parseColor("#55FFFFFF"))
            }
            elevation = 12f
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = max(24, screenWidth - 260)
            y = 220
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false
        var longPressed = false

        val longPressRunnable = Runnable {
            if (!moved) {
                longPressed = true
                autoDetect = !autoDetect
                lastFingerprint = null
                updateBubbleLabel()
            }
        }

        button.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 550)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).roundToInt()
                    val dy = (event.rawY - initialTouchY).roundToInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        params.x = (initialX + dx).coerceIn(0, max(0, screenWidth - button.width))
                        params.y = (initialY + dy).coerceIn(0, max(0, screenHeight - button.height))
                        try { windowManager?.updateViewLayout(button, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed && event.action == MotionEvent.ACTION_UP) {
                        if (overlayRoot != null && !processing) {
                            clearTranslationOverlay()
                        } else {
                            captureAndTranslate()
                        }
                    }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(button, params)
            bubble = button
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun updateBubbleLabel(override: String? = null) {
        val label = override ?: when {
            processing -> "در حال ترجمه..."
            overlayRoot != null -> "بستن ترجمه"
            !modelReady -> "آماده‌سازی..."
            autoDetect -> "خودکار: روشن"
            else -> "ترجمه"
        }
        bubble?.text = label
    }

    private fun captureAndTranslate() {
        if (processing) return
        val reader = imageReader ?: return

        // Hide floating controls briefly so they don't cover comic speech bubbles during capture.
        bubble?.visibility = View.INVISIBLE
        overlayRoot?.visibility = View.INVISIBLE
        reader.setOnImageAvailableListener(null, null)

        mainHandler.postDelayed({
            var image: Image? = null
            try {
                image = reader.acquireLatestImage()
                bubble?.visibility = View.VISIBLE
                if (image == null) {
                    clearTranslationOverlay()
                    reader.setOnImageAvailableListener(frameListener, mainHandler)
                    return@postDelayed
                }
                val bitmap = imageToBitmap(image)
                image.close()
                image = null
                reader.setOnImageAvailableListener(frameListener, mainHandler)
                translateBitmap(bitmap)
            } catch (_: Exception) {
                image?.close()
                bubble?.visibility = View.VISIBLE
                reader.setOnImageAvailableListener(frameListener, mainHandler)
                updateBubbleLabel("خطای تصویر")
                mainHandler.postDelayed({ updateBubbleLabel() }, 1600)
            }
        }, 160)
    }

    private fun translateBitmap(bitmap: Bitmap) {
        if (processing) return
        processing = true
        updateBubbleLabel("در حال ترجمه...")
        scope.launch {
            try {
                val client = translator ?: throw IllegalStateException("Translator missing")
                if (!modelReady) {
                    client.downloadModelIfNeeded().await()
                    modelReady = true
                }
                val translated = recognizeAndTranslate(bitmap, client)
                if (translated.isEmpty()) {
                    clearTranslationOverlay()
                    updateBubbleLabel("متنی پیدا نشد")
                    mainHandler.postDelayed({ updateBubbleLabel() }, 1600)
                } else {
                    showTranslations(translated, bitmap)
                }
            } catch (_: Exception) {
                clearTranslationOverlay()
                updateBubbleLabel("خطا در ترجمه")
                mainHandler.postDelayed({ updateBubbleLabel() }, 1800)
            } finally {
                processing = false
                updateBubbleLabel()
            }
        }
    }

    private fun fingerprint(image: Image): Long {
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        var hash = 1125899906842597L
        val step = max(1, bytes.size / 500)
        var i = 0
        while (i < bytes.size) {
            hash = 31 * hash + (bytes[i].toInt() and 0xff)
            i += step
        }
        return hash
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = max(1, plane.pixelStride)
        val rowStride = plane.rowStride
        val rowPadding = max(0, rowStride - pixelStride * image.width)
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
    }

    private suspend fun recognizeAndTranslate(
        bitmap: Bitmap,
        client: Translator
    ): List<OverlayTranslation> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val result: Text = try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        } finally {
            recognizer.close()
        }

        val bubbles = mergeComicSpeechBubbles(result.textBlocks, bitmap.width, bitmap.height)
        val output = mutableListOf<OverlayTranslation>()
        for (bubbleBlock in bubbles) {
            val cleaned = cleanComicText(bubbleBlock.text)
            if (cleaned.length < 2) continue
            val translated = client.translate(cleaned).await().trim()
            if (translated.isBlank()) continue
            val rect = bubbleBlock.rect
            output += OverlayTranslation(
                text = translated,
                left = rect.left.toFloat() / bitmap.width,
                top = rect.top.toFloat() / bitmap.height,
                right = rect.right.toFloat() / bitmap.width,
                bottom = rect.bottom.toFloat() / bitmap.height
            )
        }
        return output
    }

    /**
     * Merges OCR blocks that belong to the same comic speech bubble so sentences are
     * translated as complete dialogue instead of broken line fragments.
     */
    private fun mergeComicSpeechBubbles(
        blocks: List<Text.TextBlock>,
        imageWidth: Int,
        imageHeight: Int
    ): List<MergedBlock> {
        val raw = blocks.mapNotNull { block ->
            val box = block.boundingBox ?: return@mapNotNull null
            val txt = block.text.trim()
            if (txt.isBlank()) return@mapNotNull null
            // Ignore tiny status-bar clock/battery artifacts at the very top edge
            if (box.bottom < (imageHeight * 0.032f) && txt.length <= 6) return@mapNotNull null
            MergedBlock(Rect(box), txt)
        }.sortedWith(compareBy({ it.rect.top / 40 }, { it.rect.left }))

        val merged = mutableListOf<MergedBlock>()
        val maxVerticalGap = (imageHeight * 0.022f).roundToInt()
        val maxHorizontalShift = (imageWidth * 0.08f).roundToInt()

        for (current in raw) {
            val targetIndex = merged.indexOfFirst { existing ->
                val verticalGap = current.rect.top - existing.rect.bottom
                val horizontalOverlap = min(existing.rect.right, current.rect.right) -
                    max(existing.rect.left, current.rect.left)
                val centerDiff = abs(existing.rect.centerX() - current.rect.centerX())

                verticalGap in -16..maxVerticalGap &&
                    (horizontalOverlap > 0 || centerDiff <= maxHorizontalShift)
            }
            if (targetIndex >= 0) {
                val existing = merged[targetIndex]
                existing.rect.union(current.rect)
                existing.text = "${existing.text} ${current.text}"
            } else {
                merged += current
            }
        }
        return merged
    }

    private fun cleanComicText(raw: String): String {
        return raw
            .replace("-\n", "")
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun showTranslations(items: List<OverlayTranslation>, source: Bitmap) {
        clearTranslationOverlay()
        if (items.isEmpty()) return

        val root = FrameLayout(this)
        val params = WindowManager.LayoutParams(
            screenWidth, screenHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        val minBoxWidth = (screenWidth * 0.24f).roundToInt()
        val maxBoxWidth = (screenWidth * 0.72f).roundToInt()

        items.forEach { item ->
            val rawLeft = (item.left * screenWidth).roundToInt()
            val rawTop = (item.top * screenHeight).roundToInt()
            val rawRight = (item.right * screenWidth).roundToInt()
            val rawBottom = (item.bottom * screenHeight).roundToInt()

            val padX = 14
            val padY = 10
            var width = max(minBoxWidth, (rawRight - rawLeft) + padX * 2).coerceAtMost(maxBoxWidth)
            val centerX = (rawLeft + rawRight) / 2
            val left = (centerX - width / 2).coerceIn(12, max(12, screenWidth - width - 12))
            width = min(width, screenWidth - left - 12)

            val top = (rawTop - padY).coerceIn(16, max(16, screenHeight - 80))
            val originalHeight = max(56, (rawBottom - rawTop) + padY * 2)

            val isBubbleLight = isBubbleInteriorLight(source, item)
            val fillColor = if (isBubbleLight) Color.argb(248, 253, 252, 248) else Color.argb(238, 22, 24, 32)
            val strokeColor = if (isBubbleLight) Color.argb(90, 30, 35, 45) else Color.argb(95, 255, 255, 255)
            val textColor = if (isBubbleLight) Color.parseColor("#12141A") else Color.parseColor("#F8FAFC")

            val fontSizeSp = when {
                item.text.length > 130 -> 10.5f
                item.text.length > 85 -> 11.5f
                item.text.length > 45 -> 12.5f
                else -> 13.5f
            }

            val textView = TextView(this).apply {
                text = item.text
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
                setLineSpacing(2f, 1.08f)
                gravity = Gravity.CENTER
                textDirection = View.TEXT_DIRECTION_RTL
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setPadding(16, 10, 16, 10)
                ellipsize = TextUtils.TruncateAt.END
                maxLines = 7
                background = GradientDrawable().apply {
                    setColor(fillColor)
                    cornerRadius = 24f
                    setStroke(2, strokeColor)
                }
                elevation = 6f
            }

            // Measure natural height so Persian text never gets clipped vertically
            val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(screenHeight - top - 16, View.MeasureSpec.AT_MOST)
            textView.measure(widthSpec, heightSpec)
            val finalHeight = max(originalHeight, textView.measuredHeight)
                .coerceAtMost(max(64, screenHeight - top - 16))

            root.addView(
                textView,
                FrameLayout.LayoutParams(width, finalHeight).apply {
                    leftMargin = left
                    topMargin = top
                }
            )
        }

        try {
            windowManager?.addView(root, params)
            overlayRoot = root
            updateBubbleLabel()
            mainHandler.postDelayed({ clearTranslationOverlay() }, 30000)
        } catch (_: Exception) {
        }
    }

    private fun isBubbleInteriorLight(bitmap: Bitmap, item: OverlayTranslation): Boolean {
        val l = (item.left * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
        val t = (item.top * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)
        val r = (item.right * bitmap.width).roundToInt().coerceIn(l + 1, bitmap.width)
        val b = (item.bottom * bitmap.height).roundToInt().coerceIn(t + 1, bitmap.height)

        var lightSamples = 0
        var totalSamples = 0
        val stepX = max(1, (r - l) / 6)
        val stepY = max(1, (b - t) / 6)
        var x = l
        while (x < r) {
            var y = t
            while (y < b) {
                val c = bitmap.getPixel(x, y)
                val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                if (lum > 175.0) lightSamples++
                totalSamples++
                y += stepY
            }
            x += stepX
        }
        return totalSamples == 0 || lightSamples * 2 >= totalSamples
    }

    private fun clearTranslationOverlay() {
        overlayRoot?.let { try { windowManager?.removeView(it) } catch (_: Exception) {} }
        overlayRoot = null
        updateBubbleLabel()
    }

    override fun onDestroy() {
        scope.cancel()
        clearTranslationOverlay()
        bubble?.let { try { windowManager?.removeView(it) } catch (_: Exception) {} }
        bubble = null
        translator?.close()
        translator = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        projection = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ComicLingo screen translation",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private data class MergedBlock(
        val rect: Rect,
        var text: String
    )

    private data class OverlayTranslation(
        val text: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL_ID = "com.cl.screen_translation"
        private const val NOTIFICATION_ID = 101
    }
}
