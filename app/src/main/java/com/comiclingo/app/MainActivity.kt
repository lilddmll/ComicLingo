package com.comiclingo.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val intent = Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, intent)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                var message by remember { mutableStateOf("برای ترجمه روی برنامه‌های دیگر، مجوز نمایش شناور و ضبط صفحه لازم است.") }
                Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text("ComicLingo", style = MaterialTheme.typography.headlineLarge)
                    Text("مترجم شناور کمیک و PDF")
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("روش استفاده")
                            Text("۱. مجوز نمایش روی برنامه‌های دیگر را فعال کن.")
                            Text("۲. شروع مترجم شناور را بزن و اجازه ضبط صفحه را تأیید کن.")
                            Text("۳. برنامه PDF یا کمیک را باز کن و دکمه شناور را لمس کن.")
                            Text("۴. پس از پردازش، ترجمه‌ها روی همان صفحه نمایش داده می‌شوند.")
                        }
                    }
                    Button(
                        onClick = {
                            if (!Settings.canDrawOverlays(this@MainActivity)) {
                                message = "مجوز نمایش روی برنامه‌های دیگر را فعال کن، سپس دوباره دکمه را بزن."
                                startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:$packageName")
                                    )
                                )
                            } else {
                                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                projectionLauncher.launch(manager.createScreenCaptureIntent())
                                message = "درخواست اجازه ضبط صفحه ارسال شد."
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("شروع مترجم شناور") }

                    OutlinedButton(
                        onClick = {
                            stopService(Intent(this@MainActivity, ScreenCaptureService::class.java))
                            message = "مترجم متوقف شد."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("توقف مترجم") }

                    Text(message, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "نکته: اندروید هنگام ضبط صفحه اعلان دائمی نشان می‌دهد. برخی برنامه‌ها ممکن است گرفتن تصویر صفحه را مسدود کنند.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
