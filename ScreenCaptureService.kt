package com.comiclingo.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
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
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.view.View
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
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
    private var bubble: Button? = null
    private var overlayRoot: FrameLayout? = null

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
                if (autoDetect && !processing && now - lastAutoTranslationAt > 3500) {
                    val fingerprint = fingerprint(image)
                    val previous = lastFingerprint
                    lastFingerprint = fingerprint
                    if (previous != null && previous != fingerprint) {
                        lastChangeAt = now
                    } else if (previous != null && lastChangeAt > 0L &&
                        now - lastChangeAt > 1200 && now - lastAutoTranslationAt > 5000) {
                        lastAutoTranslationAt = now
                        lastChangeAt = 0L
                        val bitmap = imageToBitmap(image)
                        mainHandler.post { translateBitmap(bitmap) }
                    }
                }
            } catch (_: Exception) {
                // Ignore transient frames; manual capture remains available.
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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ComicLingo فعال است")
            .setContentText("برای ترجمه صفحه دکمه شناور را لمس کن.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, notification)

        if (projection == null) {
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            @Suppress("DEPRECATION")
            val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
            if (data == null) { stopSelf(); return START_NOT_STICKY }
            try {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projection = manager.getMediaProjection(resultCode, data)
                projection?.registerCallback(projectionCallback, mainHandler)
                setupCapture()
                addFloatingButton()
            } catch (_: Exception) { stopSelf() }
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

    private fun addFloatingButton() {
        val button = Button(this).apply {
            text = "ترجمه"
            textSize = 12f
            setPadding(10, 2, 10, 2)
            setOnClickListener { captureAndTranslate() }
            setOnLongClickListener {
                autoDetect = !autoDetect
                text = if (autoDetect) "خودکار: روشن" else "ترجمه"
                lastFingerprint = null
                true
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = 18; y = 180 }
        try { windowManager?.addView(button, params); bubble = button }
        catch (_: Exception) { stopSelf() }
    }

    private fun captureAndTranslate() {
        if (processing) return
        val reader = imageReader ?: return
        // Listener normally consumes frames; disable it briefly to obtain a clean latest frame.
        reader.setOnImageAvailableListener(null, null)
        mainHandler.postDelayed({
            var image: Image? = null
            try {
                image = reader.acquireLatestImage()
                if (image == null) {
                    bubble?.text = if (autoDetect) "خودکار: روشن" else "ترجمه"
                    reader.setOnImageAvailableListener(frameListener, mainHandler)
                    return@postDelayed
                }
                val bitmap = imageToBitmap(image)
                image.close(); image = null
                reader.setOnImageAvailableListener(frameListener, mainHandler)
                translateBitmap(bitmap)
            } catch (_: Exception) {
                image?.close()
                reader.setOnImageAvailableListener(frameListener, mainHandler)
                bubble?.text = "ترجمه"
            }
        }, 220)
    }

    private fun translateBitmap(bitmap: Bitmap) {
        if (processing) return
        processing = true
        bubble?.text = "..."
        scope.launch {
            try {
                val translated = recognizeAndTranslate(bitmap)
                showTranslations(translated, bitmap)
                bubble?.text = if (autoDetect) "خودکار: روشن" else "ترجمه"
            } catch (_: Exception) {
                bubble?.text = "خطا"
                mainHandler.postDelayed({ bubble?.text = if (autoDetect) "خودکار: روشن" else "ترجمه" }, 1800)
            } finally { processing = false }
        }
    }

    private fun fingerprint(image: Image): Long {
        val plane = image.planes[0]
        val buffer = plane.buffer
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
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
    }

    private suspend fun recognizeAndTranslate(bitmap: Bitmap): List<OverlayTranslation> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val result = try { recognizer.process(InputImage.fromBitmap(bitmap, 0)).await() }
        finally { recognizer.close() }

        val translator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.PERSIAN)
                .build()
        )
        try {
            translator.downloadModelIfNeeded().await()
            val output = mutableListOf<OverlayTranslation>()
            for (block in result.textBlocks) {
                val rect = block.boundingBox ?: continue
                val source = block.text.trim()
                if (source.isBlank()) continue
                val translated = translator.translate(source).await()
                output += OverlayTranslation(
                    translated,
                    rect.left.toFloat() / bitmap.width,
                    rect.top.toFloat() / bitmap.height,
                    rect.right.toFloat() / bitmap.width,
                    rect.bottom.toFloat() / bitmap.height
                )
            }
            return output
        } finally { translator.close() }
    }

    /*
     * Basic background cover: samples pixels just outside each OCR rectangle and
     * paints a rounded patch. This is not true image inpainting and can cover artwork.
     * It is intentionally conservative and should be treated as a preview feature.
     */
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

        items.forEach { item ->
            val padX = 7
            val padY = 5
            val left = ((item.left * screenWidth).roundToInt() - padX).coerceIn(0, screenWidth - 1)
            val top = ((item.top * screenHeight).roundToInt() - padY).coerceIn(0, screenHeight - 1)
            val right = ((item.right * screenWidth).roundToInt() + padX).coerceIn(left + 1, screenWidth)
            val bottom = ((item.bottom * screenHeight).roundToInt() + padY).coerceIn(top + 1, screenHeight)
            val width = max(72, right - left).coerceAtMost(screenWidth - left)
            val height = max(38, bottom - top).coerceAtMost(screenHeight - top)

            val patchColor = sampleBorderColor(source, item, screenWidth, screenHeight)
            val text = TextView(this).apply {
                this.text = item.text
                setTextColor(Color.BLACK)
                setBackgroundColor(patchColor)
                textSize = 11f
                gravity = Gravity.CENTER
                textDirection = View.TEXT_DIRECTION_RTL
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setPadding(3, 2, 3, 2)
            }
            root.addView(text, FrameLayout.LayoutParams(width, height).apply {
                leftMargin = left
                topMargin = top
            })
        }
        try {
            windowManager?.addView(root, params)
            overlayRoot = root
            mainHandler.postDelayed({ clearTranslationOverlay() }, 20000)
        } catch (_: Exception) { }
    }

    private fun sampleBorderColor(
        bitmap: Bitmap,
        item: OverlayTranslation,
        targetWidth: Int,
        targetHeight: Int
    ): Int {
        val scaleX = bitmap.width.toFloat() / targetWidth
        val scaleY = bitmap.height.toFloat() / targetHeight
        val l = (item.left * targetWidth * scaleX).roundToInt().coerceIn(0, bitmap.width - 1)
        val t = (item.top * targetHeight * scaleY).roundToInt().coerceIn(0, bitmap.height - 1)
        val r = (item.right * targetWidth * scaleX).roundToInt().coerceIn(l + 1, bitmap.width)
        val b = (item.bottom * targetHeight * scaleY).roundToInt().coerceIn(t + 1, bitmap.height)
        val points = listOf(
            l to max(0, t - 3), r - 1 to max(0, t - 3),
            l to min(bitmap.height - 1, b + 2), r - 1 to min(bitmap.height - 1, b + 2),
            max(0, l - 3) to t, min(bitmap.width - 1, r + 2) to t
        )
        var red = 0L; var green = 0L; var blue = 0L; var count = 0
        points.forEach { (x, y) ->
            val c = bitmap.getPixel(x, y)
            red += Color.red(c); green += Color.green(c); blue += Color.blue(c); count++
        }
        if (count == 0) return Color.WHITE
        return Color.rgb((red / count).toInt(), (green / count).toInt(), (blue / count).toInt())
    }

    private fun clearTranslationOverlay() {
        overlayRoot?.let { try { windowManager?.removeView(it) } catch (_: Exception) {} }
        overlayRoot = null
    }

    override fun onDestroy() {
        clearTranslationOverlay()
        bubble?.let { try { windowManager?.removeView(it) } catch (_: Exception) {} }
        bubble = null
        virtualDisplay?.release(); virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close(); imageReader = null
        projection?.unregisterCallback(projectionCallback)
        projection?.stop(); projection = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "ComicLingo screen translation", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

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
