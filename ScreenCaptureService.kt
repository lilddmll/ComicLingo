package com.comiclingo.app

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
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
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
