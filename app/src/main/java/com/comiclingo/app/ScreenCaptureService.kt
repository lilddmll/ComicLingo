package com.comiclingo.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.nl.translate.Translator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class ScreenCaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var windowManager: WindowManager? = null
    private var bubbleBar: LinearLayout? = null
    private var statusText: TextView? = null
    private var overlayRoot: FrameLayout? = null
    private var overlayImage: ImageView? = null
    private var translator: Translator? = null

    private var rawBitmap: Bitmap? = null
    private var renderedBitmap: Bitmap? = null
    private var showingOriginal = false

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
                    val fp = fingerprint(image)
                    val prev = lastFingerprint
                    lastFingerprint = fp
                    if (prev != null && prev != fp) {
                        lastChangeAt = now
                    } else if (prev != null && lastChangeAt > 0L &&
                        now - lastChangeAt > 1100 && now - lastAutoTranslationAt > 4500
                    ) {
                        lastAutoTranslationAt = now
                        lastChangeAt = 0L
                        val bmp = imageToBitmap(image)
                        mainHandler.post { translateBitmap(bmp) }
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
        val client = ComicPipeline.createTranslator()
        translator = client
        scope.launch {
            try {
                updateStatus("آماده‌سازی...")
                client.downloadModelIfNeeded().await()
                modelReady = true
                updateStatus()
            } catch (e: Exception) {
                ComicPipeline.recordError(this@ScreenCaptureService, "ModelDownload", e)
                modelReady = false
                updateStatus("نیاز به اینترنت")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ComicLingo فعال است")
            .setContentText("مترجم شناور کمیک انگلیسی (افقی و عمودی)")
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
                addFloatingBar()
            } catch (e: Exception) {
                ComicPipeline.recordError(this, "ProjectionInit", e)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (projection == null) return
        clearOverlay()
        releaseCapture()
        setupCapture()
        repositionBubbleForOrientation()
    }

    private fun setupCapture() {
        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        densityDpi = metrics.densityDpi

        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener(frameListener, mainHandler)
        virtualDisplay = projection?.createVirtualDisplay(
            "ComicLingoScreen", screenWidth, screenHeight, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, mainHandler
        )
    }

    private fun releaseCapture() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
    }

    private fun repositionBubbleForOrientation() {
        val bar = bubbleBar ?: return
        val params = bar.layoutParams as? WindowManager.LayoutParams ?: return
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        params.x = if (isLandscape) max(16, screenWidth - 360) else max(16, screenWidth - 300)
        params.y = if (isLandscape) 48 else 180
        runCatching { windowManager?.updateViewLayout(bar, params) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addFloatingBar() {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 8, 16, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E614161F"))
                cornerRadius = 999f
                setStroke(2, Color.parseColor("#55FFFFFF"))
            }
            elevation = 12f
        }

        val mainBtn = TextView(this).apply {
            text = if (modelReady) "ترجمه" else "آماده‌سازی..."
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(14, 6, 14, 6)
        }
        statusText = mainBtn

        val compareBtn = TextView(this).apply {
            text = "اصل"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(10, 6, 10, 6)
            visibility = View.GONE
            setOnClickListener {
                if (rawBitmap == null || renderedBitmap == null) return@setOnClickListener
                showingOriginal = !showingOriginal
                overlayImage?.setImageBitmap(if (showingOriginal) rawBitmap else renderedBitmap)
                text = if (showingOriginal) "ترجمه" else "اصل"
            }
        }

        val saveBtn = TextView(this).apply {
            text = "ذخیره"
            textSize = 11f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(10, 6, 10, 6)
            visibility = View.GONE
            setOnClickListener {
                val target = renderedBitmap ?: return@setOnClickListener
                scope.launch(Dispatchers.IO) {
                    val ok = ComicPipeline.saveBitmapToGallery(this@ScreenCaptureService, target)
                    mainHandler.post {
                        Toast.makeText(
                            this@ScreenCaptureService,
                            if (ok) "در گالری ذخیره شد" else "خطا در ذخیره",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        bar.addView(mainBtn)
        bar.addView(compareBtn)
        bar.addView(saveBtn)

        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (isLandscape) max(16, screenWidth - 360) else max(16, screenWidth - 300)
            y = if (isLandscape) 48 else 180
        }

        var initialX = 0; var initialY = 0; var touchX = 0f; var touchY = 0f
        var moved = false; var longPressed = false
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressed = true
                autoDetect = !autoDetect
                lastFingerprint = null
                updateStatus()
            }
        }

        mainBtn.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x; initialY = params.y
                    touchX = event.rawX; touchY = event.rawY
                    moved = false; longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 550)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).roundToInt()
                    val dy = (event.rawY - touchY).roundToInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        params.x = (initialX + dx).coerceIn(0, max(0, screenWidth - bar.width))
                        params.y = (initialY + dy).coerceIn(0, max(0, screenHeight - bar.height))
                        runCatching { windowManager?.updateViewLayout(bar, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed && event.action == MotionEvent.ACTION_UP) {
                        if (overlayRoot != null && !processing) {
                            clearOverlay()
                        } else {
                            captureAndTranslate()
                        }
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager?.addView(bar, params)
            bubbleBar = bar
        }.onFailure {
            ComicPipeline.recordError(this, "AddBubble", it)
            stopSelf()
        }
    }

    private fun updateStatus(override: String? = null) {
        val bar = bubbleBar
        val hasOverlay = overlayRoot != null
        statusText?.text = override ?: when {
            processing -> "در حال ترجمه..."
            hasOverlay -> "بستن"
            !modelReady -> "آماده‌سازی..."
            autoDetect -> "خودکار: روشن"
            else -> "ترجمه"
        }
        if (bar != null && bar.childCount >= 3) {
            val vis = if (hasOverlay && !processing) View.VISIBLE else View.GONE
            bar.getChildAt(1).visibility = vis
            bar.getChildAt(2).visibility = vis
            if (!hasOverlay) (bar.getChildAt(1) as? TextView)?.text = "اصل"
        }
    }

    private fun captureAndTranslate() {
        if (processing) return
        val reader = imageReader ?: return

        bubbleBar?.visibility = View.INVISIBLE
        overlayRoot?.visibility = View.INVISIBLE
        reader.setOnImageAvailableListener(null, null)

        mainHandler.postDelayed({
            var image: Image? = null
            try {
                image = reader.acquireLatestImage()
                bubbleBar?.visibility = View.VISIBLE
                if (image == null) {
                    clearOverlay()
                    reader.setOnImageAvailableListener(frameListener, mainHandler)
                    return@postDelayed
                }
                val bmp = imageToBitmap(image)
                image.close()
                image = null
                reader.setOnImageAvailableListener(frameListener, mainHandler)
                translateBitmap(bmp)
            } catch (e: Exception) {
                image?.close()
                bubbleBar?.visibility = View.VISIBLE
                reader.setOnImageAvailableListener(frameListener, mainHandler)
                ComicPipeline.recordError(this, "Capture", e)
                updateStatus("خطای تصویر")
                mainHandler.postDelayed({ updateStatus() }, 1600)
            }
        }, 160)
    }

    private fun translateBitmap(bitmap: Bitmap) {
        if (processing) return
        processing = true
        updateStatus("در حال ترجمه...")
        scope.launch {
            try {
                val client = translator ?: throw IllegalStateException("Translator missing")
                if (!modelReady) {
                    client.downloadModelIfNeeded().await()
                    modelReady = true
                }
                val prepared = ComicPipeline.prepareBitmapForOcr(bitmap)
                val translated = ComicPipeline.recognizeAndTranslate(this@ScreenCaptureService, prepared, client)
                if (translated.isEmpty()) {
                    if (prepared !== bitmap) prepared.recycle()
                    bitmap.recycle()
                    clearOverlay()
                    updateStatus("متنی پیدا نشد")
                    mainHandler.postDelayed({ updateStatus() }, 1600)
                } else {
                    val rendered = ComicPipeline.renderTranslatedBitmap(prepared, translated)
                    if (prepared !== bitmap) bitmap.recycle()
                    replaceBitmaps(prepared, rendered)
                    showingOriginal = false
                    showOverlay(rendered)
                }
            } catch (e: Exception) {
                bitmap.recycle()
                ComicPipeline.recordError(this@ScreenCaptureService, "Translate", e)
                clearOverlay()
                updateStatus("خطا در ترجمه")
                mainHandler.postDelayed({ updateStatus() }, 1800)
            } finally {
                processing = false
                updateStatus()
            }
        }
    }

    private fun replaceBitmaps(raw: Bitmap, rendered: Bitmap) {
        rawBitmap?.takeIf { it !== raw && !it.isRecycled }?.recycle()
        renderedBitmap?.takeIf { it !== rendered && !it.isRecycled }?.recycle()
        rawBitmap = raw
        renderedBitmap = rendered
    }

    private fun showOverlay(bitmap: Bitmap) {
        clearOverlay(keepBitmaps = true)

        val root = FrameLayout(this)
        val params = WindowManager.LayoutParams(
            screenWidth, screenHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        val imageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        overlayImage = imageView
        root.addView(
            imageView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        runCatching {
            windowManager?.addView(root, params)
            overlayRoot = root
            updateStatus()
            mainHandler.postDelayed({ clearOverlay() }, 40000)
        }.onFailure {
            ComicPipeline.recordError(this, "OverlayAdd", it)
        }
    }

    private fun clearOverlay(keepBitmaps: Boolean = false) {
        overlayRoot?.let { runCatching { windowManager?.removeView(it) } }
        overlayRoot = null
        overlayImage = null
        if (!keepBitmaps) {
            rawBitmap?.takeIf { !it.isRecycled }?.recycle()
            renderedBitmap?.takeIf { !it.isRecycled }?.recycle()
            rawBitmap = null
            renderedBitmap = null
            showingOriginal = false
        }
        updateStatus()
    }

    private fun fingerprint(image: Image): Long {
        val plane = image.planes[0]
        val buf = plane.buffer.duplicate()
        val bytes = ByteArray(buf.remaining())
        buf.get(bytes)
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
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    override fun onDestroy() {
        scope.cancel()
        clearOverlay()
        bubbleBar?.let { runCatching { windowManager?.removeView(it) } }
        bubbleBar = null
        translator?.close()
        translator = null
        releaseCapture()
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        projection = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "ComicLingo screen translation",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL_ID = "com.cl.screen_translation"
        private const val NOTIFICATION_ID = 101
    }
}
