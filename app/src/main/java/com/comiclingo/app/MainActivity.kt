package com.comiclingo.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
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
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme {
                    val isLandscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp
                    var message by remember { mutableStateOf("حالت شناور و خواننده داخلی برای کمیک انگلیسی آماده است.") }
                    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(this@MainActivity)) }
                    var lastError by remember { mutableStateOf(ComicPipeline.readLastError(this@MainActivity)) }

                    val notificationLauncher =
                        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                            message = if (granted) "مجوز اعلان فعال شد." else "اعلان غیرفعال است؛ سرویس باز هم کار می‌کند."
                        }

                    val overlaySettingsLauncher =
                        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                            overlayGranted = Settings.canDrawOverlays(this@MainActivity)
                        }

                    @Composable
                    fun LeftCard() {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("ComicLingo", style = MaterialTheme.typography.headlineMedium)
                                Text("مترجم کمیک انگلیسی (افقی و عمودی)")
                                Text("• لمس دکمه شناور: ترجمه یا بستن")
                                Text("• لمس طولانی: حالت خودکار")
                                Text("• دکمه‌های «اصل» و «ذخیره» بعد از ترجمه ظاهر می‌شوند")
                            }
                        }
                    }

                    @Composable
                    fun RightActions() {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(
                                onClick = {
                                    overlayGranted = Settings.canDrawOverlays(this@MainActivity)
                                    if (!overlayGranted) {
                                        overlaySettingsLauncher.launch(
                                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                                        )
                                        return@Button
                                    }
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        val granted = ContextCompat.checkSelfPermission(
                                            this@MainActivity, Manifest.permission.POST_NOTIFICATIONS
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (!granted) {
                                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                            return@Button
                                        }
                                    }
                                    val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                    projectionLauncher.launch(manager.createScreenCaptureIntent())
                                    message = "درخواست ضبط صفحه ارسال شد."
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("شروع مترجم شناور") }

                            OutlinedButton(
                                onClick = {
                                    startActivity(Intent(this@MainActivity, ComicReaderActivity::class.java))
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("باز کردن خواننده کمیک / PDF") }

                            OutlinedButton(
                                onClick = {
                                    stopService(Intent(this@MainActivity, ScreenCaptureService::class.java))
                                    message = "مترجم شناور متوقف شد."
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("توقف مترجم") }

                            Text("وضعیت شناور: ${if (overlayGranted) "فعال" else "غیرفعال"}")
                            Text(message, style = MaterialTheme.typography.bodyMedium)

                            lastError?.let { err ->
                                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("آخرین خطای ثبت‌شده", style = MaterialTheme.typography.labelLarge)
                                        Text(err, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            TextButton(onClick = { lastError = ComicPipeline.readLastError(this@MainActivity) }) {
                                Text("به‌روزرسانی لاگ خطا")
                            }
                        }
                    }

                    if (isLandscape) {
                        Row(
                            Modifier.fillMaxSize().padding(20.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Box(Modifier.weight(1f).verticalScroll(rememberScrollState())) { LeftCard() }
                            Box(Modifier.weight(1f).verticalScroll(rememberScrollState())) { RightActions() }
                        }
                    } else {
                        Column(
                            Modifier.fillMaxSize().padding(20.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            LeftCard()
                            RightActions()
                        }
                    }
                }
            }
        }
    }
}
