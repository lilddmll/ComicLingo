package com.comiclingo.app

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

class ComicReaderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val translator = ComicPipeline.createTranslator()

        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme {
                    val scope = rememberCoroutineScope()
                    val isLandscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp

                    var sourceBitmap by remember { mutableStateOf<Bitmap?>(null) }
                    var translatedBitmap by remember { mutableStateOf<Bitmap?>(null) }
                    var showOriginal by remember { mutableStateOf(false) }
                    var status by remember { mutableStateOf("یک تصویر یا PDF کمیک انتخاب کن.") }
                    var busy by remember { mutableStateOf(false) }

                    var pdfPfd by remember { mutableStateOf<ParcelFileDescriptor?>(null) }
                    var pdfRenderer by remember { mutableStateOf<PdfRenderer?>(null) }
                    var pdfPageCount by remember { mutableStateOf(0) }
                    var pdfPageIndex by remember { mutableStateOf(0) }

                    fun closePdf() {
                        runCatching { pdfRenderer?.close() }
                        runCatching { pdfPfd?.close() }
                        pdfRenderer = null
                        pdfPfd = null
                        pdfPageCount = 0
                        pdfPageIndex = 0
                    }

                    suspend fun renderPdfPage(index: Int) {
                        val renderer = pdfRenderer ?: return
                        busy = true
                        status = "در حال رندر صفحه ${index + 1}..."
                        try {
                            val bmp = withContext(Dispatchers.IO) {
                                renderer.openPage(index).use { page ->
                                    val w = (page.width * 1.5f).toInt().coerceIn(800, 2200)
                                    val h = (page.height * 1.5f).toInt().coerceIn(1000, 3200)
                                    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    page.render(out, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    out
                                }
                            }
                            sourceBitmap?.takeIf { !it.isRecycled }?.recycle()
                            translatedBitmap?.takeIf { !it.isRecycled }?.recycle()
                            sourceBitmap = bmp
                            translatedBitmap = null
                            showOriginal = false
                            pdfPageIndex = index
                            status = "صفحه ${index + 1} از $pdfPageCount آماده است."
                        } catch (e: Exception) {
                            ComicPipeline.recordError(this@ComicReaderActivity, "PdfRender", e)
                            status = "خطا در باز کردن صفحه PDF"
                        } finally {
                            busy = false
                        }
                    }

                    val picker = rememberLauncherForActivityResult(
                        ActivityResultContracts.OpenDocument()
                    ) { uri: Uri? ->
                        if (uri == null) return@rememberLauncherForActivityResult
                        scope.launch {
                            busy = true
                            closePdf()
                            try {
                                val mime = contentResolver.getType(uri) ?: ""
                                if (mime.contains("pdf") || uri.toString().endsWith(".pdf", true)) {
                                    val temp = File(cacheDir, "comic_temp.pdf")
                                    withContext(Dispatchers.IO) {
                                        contentResolver.openInputStream(uri)?.use { input ->
                                            temp.outputStream().use { out -> input.copyTo(out) }
                                        }
                                    }
                                    val pfd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
                                    val renderer = PdfRenderer(pfd)
                                    pdfPfd = pfd
                                    pdfRenderer = renderer
                                    pdfPageCount = renderer.pageCount
                                    busy = false
                                    renderPdfPage(0)
                                } else {
                                    val bmp = withContext(Dispatchers.IO) {
                                        contentResolver.openInputStream(uri)?.use {
                                            android.graphics.BitmapFactory.decodeStream(it)
                                        }
                                    }
                                    if (bmp != null) {
                                        sourceBitmap?.takeIf { !it.isRecycled }?.recycle()
                                        translatedBitmap?.takeIf { !it.isRecycled }?.recycle()
                                        sourceBitmap = bmp
                                        translatedBitmap = null
                                        showOriginal = false
                                        status = "تصویر لود شد."
                                    } else {
                                        status = "خواندن تصویر ممکن نبود."
                                    }
                                }
                            } catch (e: Exception) {
                                ComicPipeline.recordError(this@ComicReaderActivity, "OpenComic", e)
                                status = "خطا در باز کردن فایل"
                            } finally {
                                busy = false
                            }
                        }
                    }

                    DisposableEffect(Unit) {
                        onDispose {
                            closePdf()
                            translator.close()
                        }
                    }

                    val activeBitmap = if (showOriginal) sourceBitmap else (translatedBitmap ?: sourceBitmap)

                    @Composable
                    fun ControlsPanel(modifier: Modifier = Modifier) {
                        Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !busy,
                                onClick = { picker.launch(arrayOf("image/*", "application/pdf")) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("انتخاب تصویر یا PDF") }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    enabled = !busy && sourceBitmap != null,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val src = sourceBitmap ?: return@Button
                                        scope.launch {
                                            busy = true
                                            status = "در حال دانلود مدل / ترجمه..."
                                            try {
                                                translator.downloadModelIfNeeded().await()
                                                val prepared = ComicPipeline.prepareBitmapForOcr(src)
                                                val bubbles = ComicPipeline.recognizeAndTranslate(
                                                    this@ComicReaderActivity, prepared, translator
                                                )
                                                val rendered = ComicPipeline.renderTranslatedBitmap(prepared, bubbles)
                                                translatedBitmap?.takeIf { !it.isRecycled }?.recycle()
                                                translatedBitmap = rendered
                                                showOriginal = false
                                                status = if (bubbles.isEmpty()) "متنی پیدا نشد." else "ترجمه آماده شد (${bubbles.size} حباب)."
                                            } catch (e: Exception) {
                                                ComicPipeline.recordError(this@ComicReaderActivity, "ReaderTranslate", e)
                                                status = "خطا در ترجمه صفحه"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                ) { Text("ترجمه صفحه") }

                                OutlinedButton(
                                    enabled = translatedBitmap != null,
                                    modifier = Modifier.weight(1f),
                                    onClick = { showOriginal = !showOriginal }
                                ) { Text(if (showOriginal) "ترجمه" else "اصل") }
                            }

                            if (pdfPageCount > 1) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        enabled = !busy && pdfPageIndex > 0,
                                        modifier = Modifier.weight(1f),
                                        onClick = { scope.launch { renderPdfPage(pdfPageIndex - 1) } }
                                    ) { Text("قبلی") }
                                    OutlinedButton(
                                        enabled = !busy && pdfPageIndex < pdfPageCount - 1,
                                        modifier = Modifier.weight(1f),
                                        onClick = { scope.launch { renderPdfPage(pdfPageIndex + 1) } }
                                    ) { Text("بعدی") }
                                }
                            }

                            OutlinedButton(
                                enabled = !busy && (translatedBitmap != null || sourceBitmap != null),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val target = translatedBitmap ?: sourceBitmap ?: return@OutlinedButton
                                    scope.launch {
                                        val ok = withContext(Dispatchers.IO) {
                                            ComicPipeline.saveBitmapToGallery(this@ComicReaderActivity, target, "ComicReader")
                                        }
                                        status = if (ok) "در گالری ذخیره شد." else "ذخیره ناموفق بود."
                                    }
                                }
                            ) { Text("ذخیره صفحه") }

                            Text(status, style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    if (isLandscape) {
                        Row(Modifier.fillMaxSize().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            ControlsPanel(Modifier.width(260.dp).fillMaxHeight())
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                activeBitmap?.let {
                                    Image(bitmap = it.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize())
                                }
                            }
                        }
                    } else {
                        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            ControlsPanel(Modifier.fillMaxWidth())
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                activeBitmap?.let {
                                    Image(bitmap = it.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize())
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
